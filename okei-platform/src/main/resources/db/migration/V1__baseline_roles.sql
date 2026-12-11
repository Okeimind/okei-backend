-- Papéis do banco e função que abre o contexto de tenant.
--
-- Quem aplica: o usuário administrador do banco (o superusuário do contêiner de teste e
-- do Compose local). Criar papéis exige CREATEROLE, e dar BYPASSRLS ao app_bootstrap
-- exige um administrador com BYPASSRLS. Nenhum papel criado aqui recebe esses atributos,
-- salvo o BYPASSRLS do app_bootstrap.
--
-- Papéis são objetos do cluster. O bloco abaixo cria o papel que falta e reaplica os
-- atributos de todos, para a migração rodar em mais de um banco do mesmo cluster.
-- Reaplicar LOGIN reativa um papel que alguém tenha desligado à mão.
-- A migração não define senha: quem cria a senha e a injeta é o ambiente.
--
-- Papéis:
--   app_migrator   aplica as migrações e é dono das tabelas; nunca usado em runtime
--   app_api        runtime da API, sempre com contexto de tenant
--   app_worker     runtime dos jobs, sempre com contexto de tenant
--   app_seal       runtime do selo, sempre com contexto de tenant
--   app_validator  runtime do validador público; lê só a projeção pública já mascarada
--   app_bootstrap  NOLOGIN e BYPASSRLS; dono apenas das funções de bootstrap
--
-- Padrão de tabela de tenant (o guia completo está em docs/dev/tenant-isolation.md):
--
--   SET LOCAL ROLE app_migrator;
--   CREATE TABLE <tabela> (
--     ...,
--     organization_id uuid NOT NULL,
--     account_id      uuid NOT NULL,
--     environment     text NOT NULL CHECK (environment IN ('production', 'sandbox'))
--   );
--   ALTER TABLE <tabela> ENABLE ROW LEVEL SECURITY;
--   ALTER TABLE <tabela> FORCE ROW LEVEL SECURITY;
--   CREATE POLICY tenant_isolation ON <tabela>
--     USING (
--       NULLIF(current_setting('app.xact_id', true), '') = pg_current_xact_id_if_assigned()::text
--       AND environment = NULLIF(current_setting('app.env', true), '')
--       AND organization_id = NULLIF(current_setting('app.org_id', true), '')::uuid
--       AND CASE NULLIF(current_setting('app.scope', true), '')
--             WHEN 'org'     THEN true
--             WHEN 'account' THEN account_id = NULLIF(current_setting('app.account_id', true), '')::uuid
--             ELSE false
--           END)
--     WITH CHECK (<a mesma expressão>);
--   RESET ROLE;
--
-- Variável ausente ou vazia vira NULL, a comparação não é verdadeira e a linha não
-- aparece. Sem contexto, a consulta devolve zero linhas, sem erro.
--
-- app.xact_id amarra o contexto à transação que o abriu: open_tenant_context grava o id da
-- transação corrente, e a política só aceita o contexto quando esse id é o da transação em
-- curso. Um valor app.* gravado na sessão (SET sem LOCAL, set_config com false) continua
-- na conexão depois do COMMIT, mas a transação seguinte tem outro id e não vê nada.

DO $$
DECLARE
  login_role text;
BEGIN
  FOREACH login_role IN ARRAY
      ARRAY['app_migrator', 'app_api', 'app_worker', 'app_seal', 'app_validator'] LOOP
    BEGIN
      EXECUTE format('CREATE ROLE %I', login_role);
    EXCEPTION WHEN duplicate_object THEN
      NULL;
    END;
    EXECUTE format(
        'ALTER ROLE %I LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS',
        login_role);
  END LOOP;

  BEGIN
    CREATE ROLE app_bootstrap;
  EXCEPTION WHEN duplicate_object THEN
    NULL;
  END;
  ALTER ROLE app_bootstrap NOLOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION BYPASSRLS;
END
$$;

-- O app_migrator cria objetos no schema; os papéis de runtime só o usam.
REVOKE CREATE ON SCHEMA public FROM PUBLIC;
GRANT USAGE, CREATE ON SCHEMA public TO app_migrator;
GRANT USAGE ON SCHEMA public TO app_api, app_worker, app_seal, app_validator;

-- Função nova nasce sem EXECUTE para PUBLIC; cada migração concede a quem precisa.
ALTER DEFAULT PRIVILEGES FOR ROLE app_migrator REVOKE EXECUTE ON FUNCTIONS FROM PUBLIC;

-- Abre o contexto de tenant da transação. Valida a combinação e grava as quatro
-- variáveis com set_config(nome, valor, true), que equivale a SET LOCAL: no fim da
-- transação elas voltam ao valor da sessão, vazio se ninguém fez SET de sessão.
-- Grava também app.xact_id com o id da transação; a política exige esse id igual ao da
-- transação em curso, e assim ignora qualquer valor que tenha sobrado na sessão.
-- pg_current_xact_id() atribui um id à transação, mesmo só de leitura; por isso a função
-- não roda numa réplica em recuperação.
-- SECURITY INVOKER: a função não dá privilégio a quem a chama. Em autocommit o contexto
-- termina junto com o próprio SELECT; a chamada precisa estar dentro da transação.
CREATE FUNCTION public.open_tenant_context(
    p_scope text,
    p_environment text,
    p_organization_id uuid,
    p_account_id uuid)
  RETURNS void
  LANGUAGE plpgsql
  VOLATILE
  SECURITY INVOKER
AS $$
BEGIN
  IF p_scope IS NULL OR p_scope NOT IN ('org', 'account') THEN
    RAISE EXCEPTION USING ERRCODE = 'TC001', MESSAGE = 'invalid tenant scope';
  END IF;
  IF p_environment IS NULL OR p_environment NOT IN ('production', 'sandbox') THEN
    RAISE EXCEPTION USING ERRCODE = 'TC001', MESSAGE = 'invalid tenant environment';
  END IF;
  IF p_organization_id IS NULL THEN
    RAISE EXCEPTION USING ERRCODE = 'TC001', MESSAGE = 'organization id is required';
  END IF;
  IF p_scope = 'account' AND p_account_id IS NULL THEN
    RAISE EXCEPTION USING ERRCODE = 'TC001', MESSAGE = 'account scope requires an account id';
  END IF;
  IF p_scope = 'org' AND p_account_id IS NOT NULL THEN
    RAISE EXCEPTION USING ERRCODE = 'TC001', MESSAGE = 'org scope does not take an account id';
  END IF;

  PERFORM pg_catalog.set_config('app.scope', p_scope, true);
  PERFORM pg_catalog.set_config('app.env', p_environment, true);
  PERFORM pg_catalog.set_config('app.org_id', p_organization_id::text, true);
  -- Em escopo org a conta fica vazia, para uma segunda chamada não herdar a anterior.
  PERFORM pg_catalog.set_config('app.account_id', coalesce(p_account_id::text, ''), true);
  PERFORM pg_catalog.set_config('app.xact_id', pg_catalog.pg_current_xact_id()::text, true);
END;
$$;

ALTER FUNCTION public.open_tenant_context(text, text, uuid, uuid) OWNER TO app_migrator;
REVOKE ALL ON FUNCTION public.open_tenant_context(text, text, uuid, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.open_tenant_context(text, text, uuid, uuid)
  TO app_api, app_worker, app_seal;
