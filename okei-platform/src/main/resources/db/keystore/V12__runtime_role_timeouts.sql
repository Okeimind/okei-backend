-- Keystore: prazos do servidor nos papéis de runtime.
--
-- Quem aplica: o administrador do banco do keystore, como a V1. ALTER ROLE ... SET pede ADMIN sobre o
-- ks_app e o ks_maintainer: quem os criou já tem, e o papel criado por outro administrador precisa da
-- concessão antes (guia em docs/dev/implantacao-das-migracoes.md).
--
-- O ks_app já tinha os dois prazos, de 30 s e 60 s, desde a V5; aqui eles baixam, e ele ganha o
-- lock_timeout: a leitura de uma chave numa partição em reescrita falha logo (55P03), em vez de
-- esperar a reescrita inteira, e quem chamou repete.
--
-- O ks_maintainer ganha os dois: cada comando da reescrita e do ciclo de WAL cabe no
-- statement_timeout, contada a espera pela trava. O lock_timeout dele é o da sessão da reescrita.
--
-- O padrão do papel entra quando a sessão abre: a conexão aberta antes desta migração segue com o
-- valor antigo até fechar.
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
      ('ks_app', 'lock_timeout', '1s'),
      ('ks_app', 'statement_timeout', '3s'),
      ('ks_app', 'idle_in_transaction_session_timeout', '30s'),
      ('ks_maintainer', 'statement_timeout', '30s'),
      ('ks_maintainer', 'idle_in_transaction_session_timeout', '30s')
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
