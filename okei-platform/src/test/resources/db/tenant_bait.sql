-- Tabela-isca dos testes de contexto de tenant. Segue o padrão de tabela de tenant
-- descrito na V1 e em docs/dev/tenant-isolation.md. Fica num schema de teste e nunca
-- entra em db/migration.

CREATE SCHEMA rls_test AUTHORIZATION app_migrator;
GRANT USAGE ON SCHEMA rls_test TO app_api, app_worker, app_seal;

SET ROLE app_migrator;

CREATE TABLE rls_test.tenant_bait (
  id              uuid PRIMARY KEY,
  organization_id uuid NOT NULL,
  account_id      uuid NOT NULL,
  environment     text NOT NULL,
  label           text NOT NULL
);

ALTER TABLE rls_test.tenant_bait ENABLE ROW LEVEL SECURITY;
ALTER TABLE rls_test.tenant_bait FORCE ROW LEVEL SECURITY;

CREATE POLICY tenant_isolation ON rls_test.tenant_bait
  USING (
    NULLIF(current_setting('app.xact_id', true), '') = pg_current_xact_id_if_assigned()::text
    AND environment = NULLIF(current_setting('app.env', true), '')
    AND organization_id = NULLIF(current_setting('app.org_id', true), '')::uuid
    AND CASE NULLIF(current_setting('app.scope', true), '')
          WHEN 'org'     THEN true
          WHEN 'account' THEN account_id = NULLIF(current_setting('app.account_id', true), '')::uuid
          ELSE false
        END)
  WITH CHECK (
    NULLIF(current_setting('app.xact_id', true), '') = pg_current_xact_id_if_assigned()::text
    AND environment = NULLIF(current_setting('app.env', true), '')
    AND organization_id = NULLIF(current_setting('app.org_id', true), '')::uuid
    AND CASE NULLIF(current_setting('app.scope', true), '')
          WHEN 'org'     THEN true
          WHEN 'account' THEN account_id = NULLIF(current_setting('app.account_id', true), '')::uuid
          ELSE false
        END);

GRANT SELECT, INSERT, UPDATE, DELETE ON rls_test.tenant_bait TO app_api, app_worker, app_seal;

RESET ROLE;
