-- Keystore: papel da reescrita diária da signer_key.
--
-- Quem aplica: o administrador da instância do keystore, como a V1.
--
-- ks_maintainer reescreve a signer_key uma vez por dia (VACUUM FULL), com só o privilégio
-- MAINTAIN na tabela (PostgreSQL 17 ou posterior). A migração não define senha: o ambiente cria e
-- injeta, como nos outros papéis.

DO $$
BEGIN
  BEGIN
    CREATE ROLE ks_maintainer;
  EXCEPTION WHEN duplicate_object THEN
    NULL;
  END;
  ALTER ROLE ks_maintainer LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS;
  EXECUTE format('GRANT CONNECT ON DATABASE %I TO ks_maintainer', current_database());
END
$$;

GRANT USAGE ON SCHEMA public TO ks_maintainer;

SET LOCAL ROLE ks_migrator;

GRANT MAINTAIN ON signer_key TO ks_maintainer;

RESET ROLE;
