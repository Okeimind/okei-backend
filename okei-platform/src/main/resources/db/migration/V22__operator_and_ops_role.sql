-- Operadores da plataforma (tabela operator, do módulo iam) e o papel app_ops da ferramenta de
-- operação em linha de comando (perfil ops).
--
-- operator não tem tenant e não tem RLS: o cadastro dos operadores não pertence a organização
-- nenhuma. A mudança do cadastro fica na própria linha (created_by, status_changed_at,
-- status_changed_by), sem evento de trilha. created_by é nulo só no primeiro operador, criado
-- com --bootstrap (índice único parcial), e nunca é o próprio operador. created_at e status_changed_at vêm do Clock da aplicação, sem DEFAULT do
-- relógio do banco.
--
-- display_name é dado pessoal em claro numa tabela sem RLS que o app_ops lê. Nasce com
-- SET STATISTICS 0: o ANALYZE não guarda amostra dele em pg_statistic, e pg_stats não o mostra.
--
-- app_ops é o login próprio da ferramenta. Não tem BYPASSRLS, não é dono de tabela nem de função
-- e não executa função de bootstrap nem de transição de fila. Nas tabelas de tenant, roda sempre
-- com o contexto aberto por open_tenant_context: a organização nova entra sob a política de
-- organization, porque id = app.org_id no escopo org. Matriz, com o privilégio de tabela
-- revogado antes do de coluna (um REVOKE de coluna não vale sobre um GRANT de tabela):
--   organization   SELECT (id, status), INSERT (id, name, created_at), UPDATE (status)
--   api_credential INSERT nas colunas de criação da credencial de organização, sem account_id
--                  nem expires_at; sem SELECT, UPDATE nem DELETE
--   operator       SELECT, INSERT (id, display_name, created_at, created_by),
--                  UPDATE (status, status_changed_at, status_changed_by)
--   audit_chain    SELECT, INSERT e UPDATE (last_seq, last_hash), como os papéis que chamam o
--                  append; audit_event SELECT e INSERT
--   open_tenant_context  EXECUTE
-- Nenhum DELETE, nenhum TRUNCATE.
--
-- Os papéis de runtime leem só id e status de operator; nenhum deles grava na tabela.
--
-- A migração não define senha: quem cria a senha e a injeta é o ambiente, como em V1.
--
-- O papel roda também com um administrador do banco sem superusuário, que tem CREATEROLE,
-- CREATEDB e BYPASSRLS e pode assumir o app_migrator. Por isso o bloco abaixo: cria o papel se ele
-- não existe (a criação simultânea em outro banco do mesmo cluster chega como unique_violation, e
-- não como duplicate_object); lê o pg_roles e emite ALTER ROLE só com as cláusulas que diferem,
-- então um papel criado por outro administrador com os atributos certos passa sem que quem migra
-- tenha ADMIN sobre ele; confere SUPERUSER e REPLICATION sem alterar, porque só um superusuário
-- os tira: com um dos dois, a migração falha nomeando o papel e o atributo; e confere a filiação.
-- O app_ops não é membro de papel nenhum (lista esperada vazia): um app_ops pré-criado como
-- membro do app_migrator assumiria o dono das tabelas e tiraria a RLS forçada, e a migração falha
-- nomeando o papel e cada papel a mais.

DO $$
DECLARE
  actual      record;
  clauses     text := '';
  memberships text;
BEGIN
  BEGIN
    CREATE ROLE app_ops;
  EXCEPTION WHEN duplicate_object OR unique_violation THEN
    NULL;
  END;
  SELECT rolsuper, rolreplication, rolcanlogin, rolcreatedb, rolcreaterole, rolbypassrls
    INTO actual
    FROM pg_catalog.pg_roles
   WHERE rolname = 'app_ops';
  IF actual.rolsuper THEN
    RAISE EXCEPTION 'role app_ops has the SUPERUSER attribute; remove it before this migration';
  END IF;
  IF actual.rolreplication THEN
    RAISE EXCEPTION 'role app_ops has the REPLICATION attribute; remove it before this migration';
  END IF;
  SELECT pg_catalog.string_agg(granted.rolname, ', ' ORDER BY granted.rolname)
    INTO memberships
    FROM pg_catalog.pg_auth_members m
    JOIN pg_catalog.pg_roles granted ON granted.oid = m.roleid
    JOIN pg_catalog.pg_roles member ON member.oid = m.member
   WHERE member.rolname = 'app_ops';
  IF memberships IS NOT NULL THEN
    RAISE EXCEPTION 'role app_ops is a member of %; remove the membership before this migration',
      memberships;
  END IF;
  IF NOT actual.rolcanlogin THEN
    clauses := clauses || ' LOGIN';
  END IF;
  IF actual.rolcreatedb THEN
    clauses := clauses || ' NOCREATEDB';
  END IF;
  IF actual.rolcreaterole THEN
    clauses := clauses || ' NOCREATEROLE';
  END IF;
  IF actual.rolbypassrls THEN
    clauses := clauses || ' NOBYPASSRLS';
  END IF;
  IF clauses <> '' THEN
    EXECUTE 'ALTER ROLE app_ops' || clauses;
  END IF;
END
$$;

GRANT USAGE ON SCHEMA public TO app_ops;

SET LOCAL ROLE app_migrator;

CREATE TABLE public.operator (
  id                uuid        PRIMARY KEY,
  display_name      text        NOT NULL CHECK (char_length(display_name) BETWEEN 1 AND 200),
  status            text        NOT NULL DEFAULT 'active' CHECK (status IN ('active', 'inactive')),
  created_at        timestamptz NOT NULL,
  created_by        uuid        REFERENCES public.operator (id),
  status_changed_at timestamptz,
  status_changed_by uuid        REFERENCES public.operator (id),
  CONSTRAINT operator_status_change_check
    CHECK ((status_changed_at IS NULL) = (status_changed_by IS NULL)),
  CONSTRAINT operator_not_self_created_check CHECK (created_by <> id),
  CONSTRAINT operator_status_change_after_creation_check
    CHECK (status_changed_at >= created_at)
);

-- Só um operador sem criador: o primeiro, do --bootstrap. A ferramenta confere a tabela vazia
-- sob a trava consultiva; o índice barra também o SQL direto.
CREATE UNIQUE INDEX operator_bootstrap_key ON public.operator ((true)) WHERE created_by IS NULL;

ALTER TABLE public.operator ALTER COLUMN display_name SET STATISTICS 0;

REVOKE ALL ON public.operator FROM PUBLIC, app_api, app_worker, app_seal, app_validator, app_ops;
GRANT SELECT (id, status) ON public.operator TO app_api, app_worker, app_seal;
GRANT SELECT ON public.operator TO app_ops;
GRANT INSERT (id, display_name, created_at, created_by) ON public.operator TO app_ops;
GRANT UPDATE (status, status_changed_at, status_changed_by) ON public.operator TO app_ops;

REVOKE ALL ON public.organization FROM app_ops;
GRANT SELECT (id, status) ON public.organization TO app_ops;
GRANT INSERT (id, name, created_at) ON public.organization TO app_ops;
GRANT UPDATE (status) ON public.organization TO app_ops;

REVOKE ALL ON public.api_credential FROM app_ops;
GRANT INSERT (id, organization_id, environment, name, key_id, secret_sha256, scopes, created_at)
  ON public.api_credential TO app_ops;

REVOKE ALL ON public.audit_chain FROM app_ops;
GRANT SELECT, INSERT ON public.audit_chain TO app_ops;
GRANT UPDATE (last_seq, last_hash) ON public.audit_chain TO app_ops;

REVOKE ALL ON public.audit_event FROM app_ops;
GRANT SELECT, INSERT ON public.audit_event TO app_ops;

GRANT EXECUTE ON FUNCTION public.open_tenant_context(text, text, uuid, uuid) TO app_ops;

RESET ROLE;
