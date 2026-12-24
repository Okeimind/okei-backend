-- Keystore: banco PostgreSQL separado do principal, com migrações e histórico do Flyway próprios.
--
-- Quem aplica: o administrador do banco do keystore, dono dele, com CREATEROLE. Não precisa ser
-- superusuário; o do contêiner de teste e o do Compose local são, e a cadeia é a mesma. Nenhum
-- papel criado aqui recebe CREATEROLE. As pré-condições, com os direitos de WAL que a V8 repassa,
-- estão em docs/dev/implantacao-das-migracoes.md.
--
-- Papéis do cluster do keystore (não existem no cluster do banco principal). O bloco abaixo segue o
-- da V1 do banco principal: cria o papel que falta (a criação simultânea em outro banco chega como
-- unique_violation), falha se o papel que já existe tem um atributo que amplia poder ou é membro de
-- outro papel, e dá, com aviso, o atributo que só falta. A lista de filiações esperadas é a de
-- ExpectedRoleMemberships. A migração não define senha: quem cria a senha e a injeta é o ambiente.
--   ks_migrator  dono das tabelas; nunca usado em runtime
--   ks_app       runtime: cria, lê e apaga chaves de signatário, grava KEK e lápides
--
-- Nenhuma tabela tem dado pessoal. signer_key guarda o identificador opaco da chave, a conta, o
-- ambiente do tenant, a chave embrulhada e a versão da KEK.

-- Quem migra precisa ser o dono do banco: o REVOKE no schema public e as concessões no banco e no
-- schema dependem disso. pg_has_role aceita o próprio dono, quem herda os privilégios dele e o
-- superusuário.
DO $$
DECLARE
  owner_name text;
BEGIN
  SELECT pg_catalog.pg_get_userbyid(datdba)
    INTO owner_name
    FROM pg_catalog.pg_database
   WHERE datname = current_database();
  IF NOT pg_catalog.pg_has_role(current_user, owner_name, 'USAGE') THEN
    RAISE EXCEPTION
      'role % does not own database %; migrations must be applied by the database owner',
      current_user, current_database();
  END IF;
END
$$;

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
      ('ks_migrator', true, false, ARRAY[]::text[]),
      ('ks_app', true, false, ARRAY[]::text[])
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

-- Quem cria um papel recebe só o direito de administrá-lo. As migrações precisam também assumir o
-- ks_migrator (SET LOCAL ROLE) e agir como dono do que ele cria. Se outro administrador criou o
-- papel, a concessão é pré-condição do ambiente: já concedida, nada muda; ausente, o GRANT falha
-- com a mensagem do PostgreSQL.
DO $$
BEGIN
  IF pg_catalog.pg_has_role(current_user, 'ks_migrator', 'MEMBER WITH ADMIN OPTION')
      OR NOT pg_catalog.pg_has_role(current_user, 'ks_migrator', 'SET')
      OR NOT pg_catalog.pg_has_role(current_user, 'ks_migrator', 'USAGE') THEN
    GRANT ks_migrator TO CURRENT_USER WITH SET TRUE, INHERIT TRUE;
  END IF;
END
$$;

-- Só os papéis do keystore e o administrador abrem conexão com este banco.
DO $$
BEGIN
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
