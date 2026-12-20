-- Keystore: signer_key particionada por hash de key_ref em 16 partições, e o estado da reescrita
-- por partição.
--
-- Quem aplica: o administrador da instância do keystore, como a V1.
--
-- A reescrita diária (VACUUM FULL) prende a tabela que reescreve enquanto copia. Com 16 partições,
-- ela reescreve uma por vez e prende só um dezesseis avos das chaves de cada vez. O PostgreSQL não
-- converte tabela comum em particionada: esta migração confere que a signer_key está vazia, apaga a
-- tabela e a cria de novo particionada, na mesma transação. Com linha na tabela, ela recusa e nada
-- muda. Fica numa migração só, em vez de expandir, migrar e contrair, porque a tabela está vazia
-- em todo ambiente. O número de partições muda só por outra migração; com dado, a conversão exige
-- reescrever a tabela inteira com o serviço no ar.
--
-- Cada partição nasce com as proteções da tabela pai: chave primária em key_ref, as restrições e a
-- chave estrangeira para kek (herdadas), dono ks_migrator, alvo de estatística 0 na wrapped_key,
-- nenhum grant ao ks_app e MAINTAIN ao ks_maintainer. A partição criada depois não herda o alvo de
-- estatística nem os grants: partição nova só existe por migração, com o mesmo bloco abaixo, e a
-- reescrita confere as proteções no começo de cada rodada.
--
-- O plano genérico de um comando preparado trava todas as partições ao executar, inclusive a que
-- está sendo reescrita, e a leitura de uma chave de outra partição esperaria a reescrita. O ks_app
-- planeja cada execução com os valores (force_custom_plan), e a poda deixa só a partição da chave.
--
-- signer_key_rewrite guarda, por resto da partição, o estado da reescrita, que sobrevive à queda
-- do worker. O ks_maintainer lê a tabela e atualiza só as quatro colunas de estado.

LOCK TABLE signer_key IN ACCESS EXCLUSIVE MODE;

DO $$
BEGIN
  IF EXISTS (SELECT 1 FROM signer_key) THEN
    RAISE EXCEPTION 'keystore signer_key is not empty: the hash partition conversion runs only on'
        ' an empty table; recreate the development environment (docker compose down -v)'
      USING ERRCODE = '55000';
  END IF;
END
$$;

SET LOCAL ROLE ks_migrator;

DROP TABLE signer_key;

-- Mesmas colunas, restrições e nomes de restrição da V1.
CREATE TABLE signer_key (
  key_ref     uuid NOT NULL,
  account_id  uuid NOT NULL,
  environment text NOT NULL,
  wrapped_key bytea NOT NULL,
  kek_version integer NOT NULL,
  created_at  timestamptz NOT NULL,
  CONSTRAINT signer_key_pkey PRIMARY KEY (key_ref),
  CONSTRAINT signer_key_environment_check CHECK (environment IN ('production', 'sandbox')),
  CONSTRAINT signer_key_wrapped_key_check CHECK (octet_length(wrapped_key) = 60),
  CONSTRAINT signer_key_kek_version_fkey FOREIGN KEY (kek_version) REFERENCES kek (version)
) PARTITION BY HASH (key_ref);

ALTER TABLE ONLY signer_key ALTER COLUMN wrapped_key SET STATISTICS 0;
SELECT pg_clear_attribute_stats('public', 'signer_key', 'wrapped_key', true);
SELECT pg_clear_attribute_stats('public', 'signer_key', 'wrapped_key', false);

-- Partições signer_key_p00 a signer_key_p15, restos 0 a 15 do módulo 16.
DO $$
DECLARE
  remainder integer;
  partition_name text;
BEGIN
  FOR remainder IN 0..15 LOOP
    partition_name := format('signer_key_p%s', lpad(remainder::text, 2, '0'));
    EXECUTE format(
        'CREATE TABLE %I PARTITION OF signer_key FOR VALUES WITH (MODULUS 16, REMAINDER %s)',
        partition_name, remainder);
    EXECUTE format('ALTER TABLE %I ALTER COLUMN wrapped_key SET STATISTICS 0', partition_name);
    PERFORM pg_clear_attribute_stats('public', partition_name, 'wrapped_key', false);
    EXECUTE format('GRANT MAINTAIN ON %I TO ks_maintainer', partition_name);
  END LOOP;
END
$$;

-- O ks_app lê e grava pela tabela pai; nenhum grant nas partições.
GRANT SELECT, INSERT ON signer_key TO ks_app;

-- Linhas de estatística das colunas secretas, na signer_key, em cada partição dela e na kek, mais
-- colunas secretas com alvo diferente de 0. Só a contagem.
CREATE OR REPLACE FUNCTION secret_column_statistics()
  RETURNS integer
  LANGUAGE sql
  STABLE
  SECURITY DEFINER
  SET search_path = pg_catalog, pg_temp
AS $fn$
  WITH secret AS (
    SELECT t.relid AS relid, 'wrapped_key'::name AS attname
      FROM pg_catalog.pg_partition_tree('public.signer_key'::regclass) t
    UNION ALL
    SELECT 'public.kek'::regclass, 'wrapped_data_key'::name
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

-- A mesma contagem para a reescrita de uma partição: a pai (as duas formas de estatística), a
-- partição reescrita e a kek. Uma partição com alvo diferente de 0 faz falhar só a reescrita dela.
CREATE FUNCTION secret_column_statistics(p_partition regclass)
  RETURNS integer
  LANGUAGE sql
  STABLE
  SECURITY DEFINER
  SET search_path = pg_catalog, pg_temp
AS $fn$
  WITH secret AS (
    SELECT 'public.signer_key'::regclass AS relid, 'wrapped_key'::name AS attname
    UNION ALL
    SELECT p_partition, 'wrapped_key'::name
      FROM pg_catalog.pg_partition_tree('public.signer_key'::regclass) t
     WHERE t.relid = p_partition AND t.isleaf
    UNION ALL
    SELECT 'public.kek'::regclass, 'wrapped_data_key'::name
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

REVOKE ALL ON FUNCTION secret_column_statistics(regclass) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION secret_column_statistics(regclass) TO ks_maintainer;

-- Estado da reescrita, uma linha por resto. last_error_code é um código fixo, nunca a mensagem do
-- servidor.
CREATE TABLE signer_key_rewrite (
  partition_remainder  smallint PRIMARY KEY CHECK (partition_remainder BETWEEN 0 AND 15),
  last_success_at      timestamptz,
  last_attempt_at      timestamptz,
  consecutive_failures integer NOT NULL DEFAULT 0 CHECK (consecutive_failures >= 0),
  last_error_code      text CHECK (last_error_code IN
      ('lock_timeout', 'dead_rows_kept', 'secret_statistics', 'not_rewritten', 'failed'))
);

INSERT INTO signer_key_rewrite (partition_remainder)
  SELECT remainder FROM generate_series(0, 15) AS remainder;

GRANT SELECT ON signer_key_rewrite TO ks_maintainer;
GRANT UPDATE (last_success_at, last_attempt_at, consecutive_failures, last_error_code)
  ON signer_key_rewrite TO ks_maintainer;

RESET ROLE;

ALTER ROLE ks_app SET plan_cache_mode = 'force_custom_plan';
