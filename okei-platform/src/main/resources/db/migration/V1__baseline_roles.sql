-- Papéis do banco e função que abre o contexto de tenant.
--
-- Quem aplica: o administrador do banco, dono dele, com CREATEROLE e BYPASSRLS. Não precisa ser
-- superusuário; o do contêiner de teste e o do Compose local são, e a cadeia é a mesma. Criar
-- papéis exige CREATEROLE, e dar BYPASSRLS ao app_bootstrap exige um administrador com BYPASSRLS.
-- Nenhum papel criado aqui recebe esses atributos, salvo o BYPASSRLS do app_bootstrap. As
-- pré-condições estão em docs/dev/implantacao-das-migracoes.md.
--
-- Papéis são objetos do cluster, e a migração roda em mais de um banco do mesmo cluster. O bloco
-- abaixo cria o papel que falta, já com os atributos dele (a criação simultânea em outro banco
-- chega como unique_violation, e não como duplicate_object), e confere o papel que já existe:
--   - um atributo a mais que amplia poder (SUPERUSER, REPLICATION, BYPASSRLS, CREATEROLE, CREATEDB,
--     ou LOGIN num papel que não conecta) faz a migração falhar nomeando o papel e o atributo, sem
--     o tirar: alguém o deu, e quem opera o banco precisa saber;
--   - um atributo que só falta (LOGIN num papel desligado à mão, por exemplo) é dado com ALTER ROLE,
--     depois de um aviso com o papel e o atributo;
--   - o papel com os atributos certos, criado por outro administrador, passa sem que quem migra
--     tenha ADMIN sobre ele.
-- A filiação também é conferida: nenhum destes papéis é membro de outro, e uma filiação a mais (um
-- app_api membro do app_migrator assumiria o dono das tabelas) faz a migração falhar nomeando os
-- dois. A lista de filiações esperadas é a de ExpectedRoleMemberships.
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

-- Quem migra precisa ser o dono do banco: o REVOKE no schema public e as concessões no banco e no
-- schema dependem disso. pg_has_role aceita o próprio dono, quem herda os privilégios dele e o
-- superusuário.
DO $$
DECLARE
  owner_name text;
BEGIN
  SELECT pg_catalog.pg_get_userbyid(datdba)
    INTO owner_name
    FROM pg_catalog.pg_database
   WHERE datname = current_database();
  IF NOT pg_catalog.pg_has_role(current_user, owner_name, 'USAGE') THEN
    RAISE EXCEPTION
      'role % does not own database %; migrations must be applied by the database owner',
      current_user, current_database();
  END IF;
END
$$;

DO $$
DECLARE
  expected    record;
  actual      record;
  excess      text;
  memberships text;
  clauses     text;
BEGIN
  FOR expected IN
    SELECT * FROM (VALUES
      ('app_migrator', true, false, ARRAY[]::text[]),
      ('app_api', true, false, ARRAY[]::text[]),
      ('app_worker', true, false, ARRAY[]::text[]),
      ('app_seal', true, false, ARRAY[]::text[]),
      ('app_validator', true, false, ARRAY[]::text[]),
      ('app_bootstrap', false, true, ARRAY[]::text[])
    ) AS role (name, can_login, bypass_rls, member_of)
  LOOP
    BEGIN
      EXECUTE format('CREATE ROLE %I', expected.name)
        || CASE WHEN expected.can_login THEN ' LOGIN' ELSE '' END
        || CASE WHEN expected.bypass_rls THEN ' BYPASSRLS' ELSE '' END;
    EXCEPTION WHEN duplicate_object OR unique_violation THEN
      NULL;
    END;
    SELECT rolsuper, rolreplication, rolcanlogin, rolcreatedb, rolcreaterole, rolbypassrls
      INTO actual
      FROM pg_catalog.pg_roles
     WHERE rolname = expected.name;
    SELECT pg_catalog.string_agg(attribute.name, ', ' ORDER BY attribute.name)
      INTO excess
      FROM (VALUES
        ('SUPERUSER', actual.rolsuper),
        ('REPLICATION', actual.rolreplication),
        ('BYPASSRLS', actual.rolbypassrls AND NOT expected.bypass_rls),
        ('CREATEROLE', actual.rolcreaterole),
        ('CREATEDB', actual.rolcreatedb),
        ('LOGIN', actual.rolcanlogin AND NOT expected.can_login)
      ) AS attribute (name, present)
     WHERE attribute.present;
    IF excess IS NOT NULL THEN
      RAISE EXCEPTION 'role % has the % attribute; remove it before this migration',
        expected.name, excess;
    END IF;
    SELECT pg_catalog.string_agg(granted.rolname, ', ' ORDER BY granted.rolname)
      INTO memberships
      FROM pg_catalog.pg_auth_members m
      JOIN pg_catalog.pg_roles granted ON granted.oid = m.roleid
      JOIN pg_catalog.pg_roles member ON member.oid = m.member
     WHERE member.rolname = expected.name
       AND granted.rolname <> ALL (expected.member_of);
    IF memberships IS NOT NULL THEN
      RAISE EXCEPTION 'role % is a member of %; remove the membership before this migration',
        expected.name, memberships;
    END IF;
    clauses := '';
    IF expected.can_login AND NOT actual.rolcanlogin THEN
      RAISE WARNING 'role % lacks the LOGIN attribute; this migration adds it', expected.name;
      clauses := clauses || ' LOGIN';
    END IF;
    IF expected.bypass_rls AND NOT actual.rolbypassrls THEN
      RAISE WARNING 'role % lacks the BYPASSRLS attribute; this migration adds it', expected.name;
      clauses := clauses || ' BYPASSRLS';
    END IF;
    IF clauses <> '' THEN
      EXECUTE format('ALTER ROLE %I', expected.name) || clauses;
    END IF;
  END LOOP;
END
$$;

-- Quem cria um papel recebe só o direito de administrá-lo. As migrações precisam também assumir o
-- app_migrator (SET LOCAL ROLE), agir como dono do que ele cria depois do RESET ROLE, passar
-- funções ao app_bootstrap e, já com ele como dono, dar e tirar o EXECUTE delas; por isso a herança
-- nos dois. Se outro administrador criou o papel, a concessão é pré-condição do ambiente: já
-- concedida, nada muda; ausente, o GRANT falha com a mensagem do PostgreSQL.
DO $$
BEGIN
  IF pg_catalog.pg_has_role(current_user, 'app_migrator', 'MEMBER WITH ADMIN OPTION')
      OR NOT pg_catalog.pg_has_role(current_user, 'app_migrator', 'SET')
      OR NOT pg_catalog.pg_has_role(current_user, 'app_migrator', 'USAGE') THEN
    GRANT app_migrator TO CURRENT_USER WITH SET TRUE, INHERIT TRUE;
  END IF;
  IF pg_catalog.pg_has_role(current_user, 'app_bootstrap', 'MEMBER WITH ADMIN OPTION')
      OR NOT pg_catalog.pg_has_role(current_user, 'app_bootstrap', 'SET')
      OR NOT pg_catalog.pg_has_role(current_user, 'app_bootstrap', 'USAGE') THEN
    GRANT app_bootstrap TO CURRENT_USER WITH SET TRUE, INHERIT TRUE;
  END IF;
END
$$;

-- O app_migrator cria objetos no schema; os papéis de runtime só o usam. O app_bootstrap tem CREATE
-- porque o PostgreSQL o exige do novo dono de uma função; ele é NOLOGIN e ninguém de runtime é
-- membro dele.
REVOKE CREATE ON SCHEMA public FROM PUBLIC;
GRANT USAGE, CREATE ON SCHEMA public TO app_migrator;
GRANT CREATE ON SCHEMA public TO app_bootstrap;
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
