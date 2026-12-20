-- Keystore: contagem das estatísticas secretas sem travar as partições.
--
-- Quem aplica: o administrador da instância do keystore, como a V1.
--
-- As duas formas de secret_column_statistics() da V6 usavam pg_partition_tree, que pega
-- AccessShareLock em toda partição. Com uma partição presa em ACCESS EXCLUSIVE por outra sessão, a
-- contagem esperava por ela, e a reescrita de cada partição da rodada falhava pelo lock_timeout.
-- Agora a árvore sai de pg_inherits, que só lê o catálogo, inclusive as subpartições.

SET LOCAL ROLE ks_migrator;

CREATE OR REPLACE FUNCTION secret_column_statistics()
  RETURNS integer
  LANGUAGE sql
  STABLE
  SECURITY DEFINER
  SET search_path = pg_catalog, pg_temp
AS $fn$
  WITH RECURSIVE tree AS (
    SELECT 'public.signer_key'::regclass::oid AS relid
    UNION ALL
    SELECT i.inhrelid FROM pg_catalog.pg_inherits i JOIN tree ON i.inhparent = tree.relid
  ),
  secret AS (
    SELECT tree.relid, 'wrapped_key'::name AS attname FROM tree
    UNION ALL
    SELECT 'public.kek'::regclass::oid, 'wrapped_data_key'::name
  )
  SELECT (SELECT count(*)
            FROM pg_catalog.pg_stats s
            JOIN pg_catalog.pg_namespace n ON n.nspname = s.schemaname
            JOIN pg_catalog.pg_class c ON c.relnamespace = n.oid AND c.relname = s.tablename
            JOIN secret ON secret.relid = c.oid AND secret.attname = s.attname)::integer
       + (SELECT count(*)
            FROM pg_catalog.pg_attribute a
            JOIN secret ON secret.relid = a.attrelid AND secret.attname = a.attname
           WHERE a.attstattarget IS DISTINCT FROM 0)::integer
$fn$;

CREATE OR REPLACE FUNCTION secret_column_statistics(p_partition regclass)
  RETURNS integer
  LANGUAGE sql
  STABLE
  SECURITY DEFINER
  SET search_path = pg_catalog, pg_temp
AS $fn$
  WITH secret AS (
    SELECT 'public.signer_key'::regclass::oid AS relid, 'wrapped_key'::name AS attname
    UNION ALL
    SELECT i.inhrelid, 'wrapped_key'::name
      FROM pg_catalog.pg_inherits i
     WHERE i.inhrelid = p_partition AND i.inhparent = 'public.signer_key'::regclass
    UNION ALL
    SELECT 'public.kek'::regclass::oid, 'wrapped_data_key'::name
  )
  SELECT (SELECT count(*)
            FROM pg_catalog.pg_stats s
            JOIN pg_catalog.pg_namespace n ON n.nspname = s.schemaname
            JOIN pg_catalog.pg_class c ON c.relnamespace = n.oid AND c.relname = s.tablename
            JOIN secret ON secret.relid = c.oid AND secret.attname = s.attname)::integer
       + (SELECT count(*)
            FROM pg_catalog.pg_attribute a
            JOIN secret ON secret.relid = a.attrelid AND secret.attname = a.attname
           WHERE a.attstattarget IS DISTINCT FROM 0)::integer
$fn$;

RESET ROLE;
