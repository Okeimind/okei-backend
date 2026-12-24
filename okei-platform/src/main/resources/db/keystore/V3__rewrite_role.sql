-- Keystore: papel da reescrita diária da signer_key.
--
-- Quem aplica: o administrador da instância do keystore, como a V1.
--
-- ks_maintainer reescreve a signer_key uma vez por dia (VACUUM FULL), com só o privilégio
-- MAINTAIN na tabela (PostgreSQL 17 ou posterior). A migração não define senha: o ambiente cria e
-- injeta, como nos outros papéis.

-- O bloco segue o da V1. A única filiação esperada é pg_checkpoint, que a V8 concede: o papel já a
-- tem quando a migração roda num segundo banco do mesmo cluster.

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
      ('ks_maintainer', true, false, ARRAY['pg_checkpoint']::text[])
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

DO $$
BEGIN
  EXECUTE format('GRANT CONNECT ON DATABASE %I TO ks_maintainer', current_database());
END
$$;

GRANT USAGE ON SCHEMA public TO ks_maintainer;

SET LOCAL ROLE ks_migrator;

GRANT MAINTAIN ON signer_key TO ks_maintainer;

RESET ROLE;
