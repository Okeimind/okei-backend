-- Keystore: registro da última reescrita bem-sucedida e prazos das sessões do runtime.
--
-- Quem aplica: o administrador da instância do keystore, como a V1.
--
-- maintenance_run guarda, por tarefa, o instante da última execução bem-sucedida, vindo do Clock
-- da aplicação. A reescrita diária roda de hora em hora e só reescreve quando a última tem 23 h ou
-- mais, o que dá uma nova tentativa no mesmo dia depois de uma falha, e o alerta de 24 h sobrevive
-- ao reinício das instâncias. Só o ks_maintainer lê e grava.
--
-- O ks_app ganha prazos de sessão: nenhuma transação ociosa nem comando do runtime segura o
-- horizonte de limpeza além deles, e a reescrita não copia tupla morta por causa do runtime.

SET LOCAL ROLE ks_migrator;

CREATE TABLE maintenance_run (
  task         text        PRIMARY KEY CHECK (task IN ('signer_key_rewrite')),
  succeeded_at timestamptz NOT NULL
);

GRANT SELECT, INSERT, UPDATE ON maintenance_run TO ks_maintainer;

RESET ROLE;

ALTER ROLE ks_app SET idle_in_transaction_session_timeout = '60s';
ALTER ROLE ks_app SET statement_timeout = '30s';
