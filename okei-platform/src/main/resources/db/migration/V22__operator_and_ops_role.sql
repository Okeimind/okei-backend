-- Operadores da plataforma (tabela operator, do módulo iam) e o papel app_ops da ferramenta de
-- operação em linha de comando (perfil ops).
--
-- operator não tem tenant e não tem RLS: o cadastro dos operadores não pertence a organização
-- nenhuma. A mudança do cadastro fica na própria linha (created_by, status_changed_at,
-- status_changed_by), sem evento de trilha. created_by é nulo só no primeiro operador, criado
-- com --bootstrap (índice único parcial), e nunca é o próprio operador. created_at e
-- status_changed_at vêm do Clock da aplicação, sem DEFAULT do relógio do banco.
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
-- O papel é objeto do cluster, e quem migra pode ser um administrador sem superusuário, com
-- CREATEROLE. O bloco segue o da V1: cria o papel que falta, recusa o que tem atributo ou filiação
-- a mais e dá, com aviso, o atributo que falta. Um papel criado por outro administrador com os
-- atributos certos passa sem que quem migra tenha ADMIN sobre ele. O app_ops não é membro de papel
-- nenhum: como membro do app_migrator, ele assumiria o dono das tabelas e tiraria a RLS forçada.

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
      ('app_ops', true, false, ARRAY[]::text[])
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
