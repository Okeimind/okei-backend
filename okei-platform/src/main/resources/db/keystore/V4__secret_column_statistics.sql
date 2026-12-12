-- Keystore: colunas de material secreto fora das estatísticas do planejador.
--
-- Quem aplica: o administrador da instância do keystore, como a V1.
--
-- O ANALYZE, inclusive o do autovacuum, guarda amostras das colunas em pg_statistic, e a reescrita
-- da signer_key não mexe nelas. Uma wrapped_key amostrada sobreviveria à destruição e seria lida
-- por pg_stats por quem tem SELECT na tabela. As colunas secretas (signer_key.wrapped_key e
-- kek.wrapped_data_key) ficam com alvo de estatística 0, que tira a coluna do ANALYZE, e as
-- estatísticas já gravadas são apagadas: o alvo 0 sozinho não apaga o que já estava.
--
-- secret_column_statistics() devolve só uma contagem: linhas de estatística dessas colunas mais
-- colunas secretas com alvo diferente de 0. A reescrita diária a chama pelo ks_maintainer, que não
-- lê pg_stats, e falha se a contagem não for 0.

SET LOCAL ROLE ks_migrator;

ALTER TABLE signer_key ALTER COLUMN wrapped_key SET STATISTICS 0;
ALTER TABLE kek ALTER COLUMN wrapped_data_key SET STATISTICS 0;

SELECT pg_clear_attribute_stats('public', 'signer_key', 'wrapped_key', false);
SELECT pg_clear_attribute_stats('public', 'kek', 'wrapped_data_key', false);

CREATE FUNCTION secret_column_statistics()
  RETURNS integer
  LANGUAGE sql
  STABLE
  SECURITY DEFINER
  SET search_path = pg_catalog, pg_temp
AS $fn$
  SELECT (SELECT count(*)
            FROM pg_catalog.pg_stats s
           WHERE s.schemaname = 'public'
             AND (s.tablename, s.attname) IN (('signer_key', 'wrapped_key'),
                                              ('kek', 'wrapped_data_key')))::integer
       + (SELECT count(*)
            FROM pg_catalog.pg_attribute a
            JOIN pg_catalog.pg_class c ON c.oid = a.attrelid
            JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace AND n.nspname = 'public'
           WHERE (c.relname, a.attname) IN (('signer_key', 'wrapped_key'),
                                            ('kek', 'wrapped_data_key'))
             AND a.attstattarget IS DISTINCT FROM 0)::integer
$fn$;

REVOKE ALL ON FUNCTION secret_column_statistics() FROM PUBLIC;
GRANT EXECUTE ON FUNCTION secret_column_statistics() TO ks_maintainer;

RESET ROLE;
