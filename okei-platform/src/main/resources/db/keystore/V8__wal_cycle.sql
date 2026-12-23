-- Keystore: estado do ciclo de WAL na maintenance_run e os grants do ks_maintainer para o WAL.
--
-- Quem aplica: o administrador da instância do keystore, como a V1.
--
-- A reescrita tira a chave destruída da tabela, mas o segmento de WAL que a guarda é reciclado
-- (renomeado para um nome futuro) com os bytes dentro, até o WAL chegar de novo a ele. Ao fim de
-- cada rodada diária, o job da reescrita repete batimento, pg_switch_wal() e CHECKPOINT até dar
-- uma volta nos segmentos guardados. O estado do ciclo fica na linha wal_cycle da maintenance_run:
-- pending_since é o fim da rodada que pediu o ciclo (nulo quando não há ciclo pendente), beat é o
-- contador do batimento e succeeded_at, a última conclusão (nulo até a primeira). A linha da
-- reescrita, se existir, não muda.
--
-- O ks_maintainer já tem SELECT, INSERT e UPDATE na maintenance_run pela V5. Para o ciclo ele
-- ganha EXECUTE em pg_switch_wal() e pg_ls_waldir() e o papel pg_checkpoint, sem superusuário e
-- sem papel que leia arquivos do servidor: ele lista o pg_wal, mas não lê o conteúdo.

SET LOCAL ROLE ks_migrator;

ALTER TABLE maintenance_run DROP CONSTRAINT maintenance_run_task_check;
ALTER TABLE maintenance_run ADD CONSTRAINT maintenance_run_task_check
  CHECK (task IN ('signer_key_rewrite', 'wal_cycle'));
ALTER TABLE maintenance_run ALTER COLUMN succeeded_at DROP NOT NULL;
ALTER TABLE maintenance_run ADD COLUMN pending_since timestamptz;
ALTER TABLE maintenance_run ADD COLUMN beat bigint NOT NULL DEFAULT 0;

INSERT INTO maintenance_run (task) VALUES ('wal_cycle');

RESET ROLE;

GRANT EXECUTE ON FUNCTION pg_catalog.pg_switch_wal() TO ks_maintainer;
GRANT EXECUTE ON FUNCTION pg_catalog.pg_ls_waldir() TO ks_maintainer;
GRANT pg_checkpoint TO ks_maintainer;
