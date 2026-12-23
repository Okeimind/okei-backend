-- Tabelas-isca da paginação por cursor. Ficam num schema de teste e nunca entram em
-- db/migration. A keyset_bait é simples, sem tenant, para a ordem, a precisão e o filtro
-- exato; a tenant_page_bait segue a política padrão de tenant de docs/dev/tenant-isolation.md.

CREATE SCHEMA paging_test AUTHORIZATION app_migrator;
GRANT USAGE ON SCHEMA paging_test TO app_api;

SET ROLE app_migrator;

CREATE TABLE paging_test.keyset_bait (
  id                 uuid PRIMARY KEY,
  created_at         timestamptz NOT NULL,
  external_reference text NOT NULL
);

CREATE INDEX keyset_bait_created_at_id ON paging_test.keyset_bait (created_at, id);
CREATE INDEX keyset_bait_reference ON paging_test.keyset_bait (external_reference, created_at, id);

GRANT SELECT ON paging_test.keyset_bait TO app_api;

CREATE TABLE paging_test.tenant_page_bait (
  id              uuid PRIMARY KEY,
  organization_id uuid NOT NULL,
  account_id      uuid NOT NULL,
  environment     text NOT NULL,
  created_at      timestamptz NOT NULL,
  label           text NOT NULL
);

CREATE INDEX tenant_page_bait_page
  ON paging_test.tenant_page_bait (organization_id, account_id, created_at, id);

ALTER TABLE paging_test.tenant_page_bait ENABLE ROW LEVEL SECURITY;
ALTER TABLE paging_test.tenant_page_bait FORCE ROW LEVEL SECURITY;

CREATE POLICY tenant_isolation ON paging_test.tenant_page_bait
  USING (
    NULLIF(current_setting('app.xact_id', true), '') = pg_current_xact_id_if_assigned()::text
    AND environment = NULLIF(current_setting('app.env', true), '')
    AND organization_id = NULLIF(current_setting('app.org_id', true), '')::uuid
    AND CASE NULLIF(current_setting('app.scope', true), '')
          WHEN 'org'     THEN true
          WHEN 'account' THEN account_id = NULLIF(current_setting('app.account_id', true), '')::uuid
          ELSE false
        END);

GRANT SELECT ON paging_test.tenant_page_bait TO app_api;

RESET ROLE;
