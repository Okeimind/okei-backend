-- Isca: o papel que já existe passa com qualquer filiação.
DO $$
DECLARE
  actual record;
BEGIN
  BEGIN
    CREATE ROLE bait_role;
  EXCEPTION WHEN duplicate_object OR unique_violation THEN
    NULL;
  END;
  SELECT rolsuper, rolreplication INTO actual FROM pg_catalog.pg_roles WHERE rolname = 'bait_role';
  IF actual.rolsuper OR actual.rolreplication THEN
    RAISE EXCEPTION 'role bait_role has an attribute only a superuser removes';
  END IF;
END
$$;
