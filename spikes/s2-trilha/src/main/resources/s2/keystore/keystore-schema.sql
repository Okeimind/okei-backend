-- Esquema do keystore do spike S2. Roda numa instância PostgreSQL separada da do banco
-- principal, com credenciais próprias. Não é migração do okei-platform e não usa número de
-- versão; fica neste diretório próprio, fora das migrações do banco principal.
--
-- Quem aplica: o administrador da instância do keystore.
--
-- Papéis (do cluster do keystore; não existem no cluster do banco principal):
--   ks_migrator  dono das tabelas; nunca usado em runtime
--   ks_app       runtime: cria, lê e apaga chaves e grava lápides
--
-- Nenhuma tabela tem dado pessoal. signer_key guarda só o identificador opaco da chave, a conta,
-- o ambiente, a chave embrulhada e a versão da KEK.

DO $$
DECLARE
  login_role text;
BEGIN
  FOREACH login_role IN ARRAY ARRAY['ks_migrator', 'ks_app'] LOOP
    BEGIN
      EXECUTE format('CREATE ROLE %I', login_role);
    EXCEPTION WHEN duplicate_object THEN
      NULL;
    END;
    EXECUTE format(
        'ALTER ROLE %I LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS',
        login_role);
  END LOOP;
END
$$;

REVOKE CREATE ON SCHEMA public FROM PUBLIC;
GRANT USAGE, CREATE ON SCHEMA public TO ks_migrator;
GRANT USAGE ON SCHEMA public TO ks_app;

SET ROLE ks_migrator;

-- KEK de dados, gerada pelo KMS e guardada embrulhada por ele.
CREATE TABLE kek (
  version          integer PRIMARY KEY CHECK (version >= 1),
  wrapped_data_key bytea NOT NULL,
  created_at       timestamptz NOT NULL,
  retired_at       timestamptz
);

-- Chave do signatário embrulhada pela KEK de dados com AES-256-GCM,
-- AAD = key_ref (16 bytes) || account_id (16 bytes).
CREATE TABLE signer_key (
  key_ref     uuid PRIMARY KEY,
  account_id  uuid NOT NULL,
  environment text NOT NULL CHECK (environment IN ('production', 'sandbox')),
  wrapped_key bytea NOT NULL,
  kek_version integer NOT NULL REFERENCES kek (version),
  created_at  timestamptz NOT NULL
);

-- Cópia local das lápides. Só recebe INSERT; o gatilho recusa UPDATE e DELETE até para o dono.
CREATE TABLE tombstone_log (
  key_ref      uuid PRIMARY KEY,
  destroyed_at timestamptz NOT NULL
);

CREATE FUNCTION tombstone_log_append_only() RETURNS trigger
  LANGUAGE plpgsql AS $fn$
BEGIN
  RAISE EXCEPTION 'tombstone_log is append-only' USING ERRCODE = '42501';
END
$fn$;

CREATE TRIGGER tombstone_log_append_only
  BEFORE UPDATE OR DELETE ON tombstone_log
  FOR EACH ROW EXECUTE FUNCTION tombstone_log_append_only();

CREATE TRIGGER tombstone_log_no_truncate
  BEFORE TRUNCATE ON tombstone_log
  FOR EACH STATEMENT EXECUTE FUNCTION tombstone_log_append_only();

GRANT SELECT, INSERT ON kek TO ks_app;
GRANT SELECT, INSERT, DELETE ON signer_key TO ks_app;
GRANT SELECT, INSERT ON tombstone_log TO ks_app;

RESET ROLE;
