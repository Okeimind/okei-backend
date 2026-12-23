-- Operadores da plataforma (tabela operator, do módulo iam) e o papel app_ops da ferramenta de
-- operação em linha de comando (perfil ops).
--
-- operator não tem tenant e não tem RLS: o cadastro dos operadores não pertence a organização
-- nenhuma. A mudança do cadastro fica na própria linha (created_by, status_changed_at,
-- status_changed_by), sem evento de trilha. created_by é nulo só no primeiro operador, criado
-- com --bootstrap. created_at e status_changed_at vêm do Clock da aplicação, sem DEFAULT do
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

DO $$
BEGIN
  BEGIN
    CREATE ROLE app_ops;
  EXCEPTION WHEN duplicate_object THEN
    NULL;
  END;
  ALTER ROLE app_ops LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS;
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
    CHECK ((status_changed_at IS NULL) = (status_changed_by IS NULL))
);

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
