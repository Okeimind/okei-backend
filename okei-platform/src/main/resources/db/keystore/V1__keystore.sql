-- Keystore: banco PostgreSQL separado do principal, com migrações e histórico do Flyway próprios.
--
-- Quem aplica: o administrador da instância do keystore (o superusuário do contêiner de teste e do
-- Compose local). Criar papéis exige CREATEROLE; nenhum papel criado aqui recebe esse atributo.
--
-- Papéis do cluster do keystore (não existem no cluster do banco principal). O bloco abaixo cria
-- o papel que falta e reaplica os atributos. A migração não define senha: quem cria a senha e a
-- injeta é o ambiente.
--   ks_migrator  dono das tabelas; nunca usado em runtime
--   ks_app       runtime: cria, lê e apaga chaves de signatário, grava KEK e lápides
--
-- Nenhuma tabela tem dado pessoal. signer_key guarda o identificador opaco da chave, a conta, o
-- ambiente do tenant, a chave embrulhada e a versão da KEK.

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

  -- Só os dois papéis do keystore e o administrador abrem conexão com este banco.
  EXECUTE format('REVOKE CONNECT, TEMPORARY ON DATABASE %I FROM PUBLIC', current_database());
  EXECUTE format('GRANT CONNECT ON DATABASE %I TO ks_migrator, ks_app', current_database());
END
$$;

REVOKE CREATE ON SCHEMA public FROM PUBLIC;
GRANT USAGE, CREATE ON SCHEMA public TO ks_migrator;
GRANT USAGE ON SCHEMA public TO ks_app;

ALTER DEFAULT PRIVILEGES FOR ROLE ks_migrator REVOKE EXECUTE ON FUNCTIONS FROM PUBLIC;

SET LOCAL ROLE ks_migrator;

-- KEK de dados, gerada pelo KMS e guardada embrulhada por ele, com a versão na AAD.
CREATE TABLE kek (
  version          integer PRIMARY KEY CHECK (version >= 1),
  wrapped_data_key bytea NOT NULL,
  created_at       timestamptz NOT NULL,
  retired_at       timestamptz
);

-- Chave do signatário embrulhada pela KEK de dados com AES-256-GCM: nonce (12) || cifrado (32)
-- || tag (16). AAD = key_ref (16 bytes) || account_id (16 bytes) || ambiente (1 byte).
CREATE TABLE signer_key (
  key_ref     uuid PRIMARY KEY,
  account_id  uuid NOT NULL,
  environment text NOT NULL CHECK (environment IN ('production', 'sandbox')),
  wrapped_key bytea NOT NULL CHECK (octet_length(wrapped_key) = 60),
  kek_version integer NOT NULL REFERENCES kek (version),
  created_at  timestamptz NOT NULL
);

-- Cópia local das lápides, com o motivo. Só recebe INSERT: o gatilho recusa UPDATE, DELETE e
-- TRUNCATE de qualquer papel, inclusive do dono e do administrador.
CREATE TABLE tombstone_log (
  key_ref      uuid PRIMARY KEY,
  destroyed_at timestamptz NOT NULL,
  reason       text NOT NULL
);

CREATE FUNCTION tombstone_log_append_only() RETURNS trigger
  LANGUAGE plpgsql
  SECURITY INVOKER
AS $fn$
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
