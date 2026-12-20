-- Amarra a rota de storage da linha de file ao ambiente da linha. Sem isto, a chave de
-- file.storage_location_id referenciava só storage_location (id), e uma linha de sandbox podia
-- guardar a rota de produção. O leitor que usa a rota gravada na linha para ler o objeto, em vez da
-- rota atual do par, leria o bucket do outro ambiente.
--
-- storage_location ganha UNIQUE (id, environment), alvo da chave composta, e file referencia
-- storage_location (id, environment) pelas colunas (storage_location_id, environment). A chave
-- simples da V10 continua, como no padrão de expandir antes de contrair. A checagem da chave ignora
-- a RLS e não pede privilégio em storage_location; o erro é 23503, como para rota inexistente.
--
-- A validação percorre as linhas de file que já existem. No M1 nenhum código grava file; uma linha
-- incoerente que exista recusa a migração, e quem aplica corrige a linha antes.

SET LOCAL ROLE app_migrator;

ALTER TABLE public.storage_location
  ADD CONSTRAINT storage_location_id_environment_key UNIQUE (id, environment);

ALTER TABLE public.file
  ADD CONSTRAINT file_storage_location_environment_fkey
  FOREIGN KEY (storage_location_id, environment)
  REFERENCES public.storage_location (id, environment);

RESET ROLE;
