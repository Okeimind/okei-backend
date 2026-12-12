-- Esquema do signatário e das lápides de chave no banco principal do spike S2. Não é migração
-- do okei-platform e não usa número de versão.
--
-- Quem aplica: o administrador do banco, depois da V1 e do esquema da trilha.
--
-- signer guarda só o key_ref da chave, que fica no keystore, e os campos pessoais cifrados com a
-- subchave de campo. Tem a mesma RLS de tenant das tabelas da trilha.
--
-- signer_key_tombstone é a lápide da chave no banco principal: key_ref, data e motivo, sem dado
-- pessoal e sem tenant. O job de destruição grava com o app_worker; nenhum papel de runtime
-- altera ou apaga uma lápide.

SET ROLE app_migrator;

CREATE TABLE signer (
  id              uuid PRIMARY KEY,
  organization_id uuid NOT NULL,
  account_id      uuid NOT NULL,
  environment     text NOT NULL CHECK (environment IN ('production', 'sandbox')),
  key_ref         uuid NOT NULL,
  name_enc        bytea NOT NULL,
  phone_enc       bytea NOT NULL
);

CREATE INDEX signer_tenant_idx ON signer (organization_id, account_id);

ALTER TABLE signer ENABLE ROW LEVEL SECURITY;
ALTER TABLE signer FORCE ROW LEVEL SECURITY;

CREATE POLICY tenant_isolation ON signer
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

GRANT SELECT, INSERT ON signer TO app_api;

CREATE TABLE signer_key_tombstone (
  key_ref      uuid PRIMARY KEY,
  destroyed_at timestamptz NOT NULL,
  reason       text NOT NULL CHECK (reason IN ('purge', 'data_subject'))
);

GRANT SELECT, INSERT ON signer_key_tombstone TO app_worker;

RESET ROLE;
