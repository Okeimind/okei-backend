-- Migração de teste que segue o padrão das migrações depois da V1: o Flyway roda com o
-- administrador e a migração troca para o app_migrator, para os objetos nascerem com o
-- dono certo. O RlsCatalogIT aplica esta migração num banco à parte.

SET LOCAL ROLE app_migrator;

CREATE TABLE owner_pattern_probe (
  id              uuid PRIMARY KEY,
  organization_id uuid NOT NULL,
  account_id      uuid NOT NULL,
  environment     text NOT NULL CHECK (environment IN ('production', 'sandbox'))
);

ALTER TABLE owner_pattern_probe ENABLE ROW LEVEL SECURITY;
ALTER TABLE owner_pattern_probe FORCE ROW LEVEL SECURITY;

CREATE POLICY tenant_isolation ON owner_pattern_probe
  USING (
    environment = NULLIF(current_setting('app.env', true), '')
    AND organization_id = NULLIF(current_setting('app.org_id', true), '')::uuid
    AND CASE NULLIF(current_setting('app.scope', true), '')
          WHEN 'org'     THEN true
          WHEN 'account' THEN account_id = NULLIF(current_setting('app.account_id', true), '')::uuid
          ELSE false
        END)
  WITH CHECK (
    environment = NULLIF(current_setting('app.env', true), '')
    AND organization_id = NULLIF(current_setting('app.org_id', true), '')::uuid
    AND CASE NULLIF(current_setting('app.scope', true), '')
          WHEN 'org'     THEN true
          WHEN 'account' THEN account_id = NULLIF(current_setting('app.account_id', true), '')::uuid
          ELSE false
        END);

CREATE FUNCTION owner_pattern_probe_count() RETURNS bigint
  LANGUAGE sql STABLE
  AS 'SELECT count(*) FROM owner_pattern_probe';

RESET ROLE;
