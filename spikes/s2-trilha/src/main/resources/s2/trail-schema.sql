-- Esquema da trilha do spike S2. Não é migração do okei-platform e não usa número de versão.
--
-- Quem aplica: o administrador do banco, depois da V1__baseline_roles.sql. As tabelas nascem
-- com dono app_migrator, como no guia docs/dev/tenant-isolation.md.
--
-- audit_chain guarda a cabeça de cada cadeia (escopo): o último seq e o último hash. O append
-- trava essa linha com SELECT ... FOR UPDATE, grava o evento com seq = último + 1 e
-- prev_hash = último hash, e atualiza a cabeça, tudo na transação de negócio.
--
-- O spike não cria o gatilho contra UPDATE e DELETE nem os papéis só-INSERT da tabela de
-- eventos. Os papéis de runtime recebem só SELECT e INSERT em audit_event; o administrador
-- continua podendo reescrever tudo, e os testes de ataque usam esse acesso.

SET ROLE app_migrator;

CREATE TABLE audit_chain (
  scope           text PRIMARY KEY,
  organization_id uuid NOT NULL,
  account_id      uuid NOT NULL,
  environment     text NOT NULL CHECK (environment IN ('production', 'sandbox')),
  last_seq        bigint NOT NULL DEFAULT 0 CHECK (last_seq >= 0),
  last_hash       text CHECK (last_hash ~ '^[0-9a-f]{64}$'),
  CHECK ((last_seq = 0) = (last_hash IS NULL))
);

CREATE INDEX audit_chain_tenant_idx ON audit_chain (organization_id, account_id);

CREATE TABLE audit_event (
  organization_id uuid NOT NULL,
  account_id      uuid NOT NULL,
  environment     text NOT NULL CHECK (environment IN ('production', 'sandbox')),
  scope           text NOT NULL,
  seq             bigint NOT NULL CHECK (seq >= 1),
  prev_hash       text CHECK (prev_hash ~ '^[0-9a-f]{64}$'),
  event_type      text NOT NULL,
  occurred_at     timestamptz NOT NULL,
  data            jsonb NOT NULL,
  hash            text NOT NULL CHECK (hash ~ '^[0-9a-f]{64}$'),
  PRIMARY KEY (scope, seq),
  CHECK ((seq = 1) = (prev_hash IS NULL))
);

CREATE INDEX audit_event_tenant_idx ON audit_event (organization_id, account_id);

ALTER TABLE audit_chain ENABLE ROW LEVEL SECURITY;
ALTER TABLE audit_chain FORCE ROW LEVEL SECURITY;
ALTER TABLE audit_event ENABLE ROW LEVEL SECURITY;
ALTER TABLE audit_event FORCE ROW LEVEL SECURITY;

CREATE POLICY tenant_isolation ON audit_chain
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

CREATE POLICY tenant_isolation ON audit_event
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

-- SELECT ... FOR UPDATE exige UPDATE em pelo menos uma coluna; o grant fica nas colunas da
-- cabeça, sem as de tenant.
GRANT SELECT, INSERT ON audit_chain TO app_api, app_worker;
GRANT UPDATE (last_seq, last_hash) ON audit_chain TO app_api, app_worker;
GRANT SELECT, INSERT ON audit_event TO app_api, app_worker;

RESET ROLE;
