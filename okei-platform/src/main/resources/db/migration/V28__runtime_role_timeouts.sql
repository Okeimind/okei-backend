-- Prazos do servidor nos papéis de runtime do banco principal.
--
-- Quem aplica: o administrador do banco, como a V1. ALTER ROLE ... SET pede ADMIN sobre o papel: quem
-- o criou já tem, e o papel criado por outro administrador precisa da concessão antes (guia em
-- docs/dev/implantacao-das-migracoes.md).
--
-- statement_timeout cancela o comando que passa do prazo (57014).
-- idle_in_transaction_session_timeout encerra a sessão que deixa uma transação parada (25P03) e solta
-- as travas dela: um cliente congelado não segura linha além disso. O prazo é do papel, e não do
-- pool, para valer em toda conexão, também na aberta por fora da aplicação.
--
-- O padrão do papel entra quando a sessão abre: a conexão aberta antes desta migração segue com o
-- valor antigo até fechar. O prazo de leitura do cliente, em cada pool, é maior que o do servidor;
-- quem muda um valor daqui, numa migração nova, muda também o do pool.
--
-- Só grava o que difere, e por isso o papel que já tem os valores dispensa a concessão. Sem ela, a
-- migração falha com o nome dos papéis em que falta, e nada fica gravado.
--
-- Dois bancos do mesmo cluster podem migrar juntos: a segunda migração espera a primeira confirmar,
-- recebe 23505 ou XX000, relê o catálogo e segue se o valor já está lá.

DO $$
DECLARE
  expected record;
  without_admin text[] := '{}';
BEGIN
  <<settings>>
  FOR expected IN
    SELECT * FROM (VALUES
      ('app_api', 'statement_timeout', '10s'),
      ('app_api', 'idle_in_transaction_session_timeout', '30s'),
      ('app_worker', 'statement_timeout', '30s'),
      ('app_worker', 'idle_in_transaction_session_timeout', '30s'),
      ('app_seal', 'statement_timeout', '10s'),
      ('app_seal', 'idle_in_transaction_session_timeout', '30s'),
      ('app_validator', 'statement_timeout', '2s'),
      ('app_validator', 'idle_in_transaction_session_timeout', '30s'),
      ('app_ops', 'statement_timeout', '60s'),
      ('app_ops', 'idle_in_transaction_session_timeout', '30s')
    ) AS setting (role_name, parameter, value)
  LOOP
    FOR attempt IN 1..2 LOOP
      EXIT WHEN EXISTS (
        SELECT 1
          FROM pg_catalog.pg_db_role_setting s
          JOIN pg_catalog.pg_roles r ON r.oid = s.setrole
         WHERE s.setdatabase = 0
           AND r.rolname = expected.role_name
           AND expected.parameter || '=' || expected.value = ANY (s.setconfig));
      IF NOT pg_catalog.pg_has_role(
           current_user, expected.role_name::name, 'MEMBER WITH ADMIN OPTION') THEN
        IF expected.role_name <> ALL (without_admin) THEN
          without_admin := without_admin || expected.role_name::text;
        END IF;
        CONTINUE settings;
      END IF;
      BEGIN
        EXECUTE format(
          'ALTER ROLE %I SET %I = %L', expected.role_name, expected.parameter, expected.value);
      EXCEPTION WHEN unique_violation OR internal_error THEN
        IF attempt = 2 THEN
          RAISE;
        END IF;
      END;
    END LOOP;
    -- O valor que o catálogo guardasse noutra forma faria toda migração seguinte gravar de novo.
    IF NOT EXISTS (
      SELECT 1
        FROM pg_catalog.pg_db_role_setting s
        JOIN pg_catalog.pg_roles r ON r.oid = s.setrole
       WHERE s.setdatabase = 0
         AND r.rolname = expected.role_name
         AND expected.parameter || '=' || expected.value = ANY (s.setconfig)) THEN
      RAISE EXCEPTION 'role % setting % was not stored as expected',
        expected.role_name, expected.parameter;
    END IF;
  END LOOP;
  IF without_admin <> '{}' THEN
    RAISE EXCEPTION 'role % has no ADMIN OPTION on %; grant it before this migration',
      current_user, pg_catalog.array_to_string(without_admin, ', ')
      USING HINT = pg_catalog.format(
        'a superuser or a role with ADMIN on them runs: GRANT %s TO %I'
        ' WITH ADMIN TRUE, SET FALSE, INHERIT FALSE; see docs/dev/implantacao-das-migracoes.md',
        pg_catalog.array_to_string(
          ARRAY(SELECT pg_catalog.quote_ident(r) FROM pg_catalog.unnest(without_admin) AS r), ', '),
        current_user);
  END IF;
END
$$;
