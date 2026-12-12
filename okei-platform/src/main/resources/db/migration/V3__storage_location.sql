-- Rotas de storage do módulo files: em que provedor, endpoint, região e bucket fica cada
-- combinação de ambiente do tenant e classe de dado.
--
-- storage_location: tabela de configuração, sem dado de tenant e sem account_id. Cada objeto
-- gravado guarda o id da rota que usou, e uma rota nova não muda o lugar dos objetos antigos.
-- Uma linha por (environment, data_class): a porta de storage escolhe a rota por esse par e,
-- sem linha, recusa a gravação. Um bucket atende uma rota só, então produção e sandbox nunca
-- dividem bucket.
--
-- Esta migração não grava rotas. Endpoint, região e bucket mudam de um ambiente para outro e
-- as linhas vêm da configuração de cada ambiente.
--
-- Os papéis de runtime que gravam objetos (app_api, app_worker, app_seal) só leem as rotas. O
-- app_validator fica de fora: ele não acessa o storage.

SET LOCAL ROLE app_migrator;

CREATE TABLE public.storage_location (
  id          uuid PRIMARY KEY,
  provider    text NOT NULL CHECK (provider ~ '^[a-z][a-z0-9-]{0,62}$'),
  endpoint    text NOT NULL CHECK (endpoint ~ '^https?://[^/?#[:space:]]+(/[^?#[:space:]]*)?$'),
  region      text NOT NULL CHECK (region ~ '^[a-z0-9][a-z0-9-]{0,62}$'),
  bucket      text NOT NULL CHECK (bucket ~ '^[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]$'),
  environment text NOT NULL CHECK (environment IN ('production', 'sandbox')),
  data_class  text NOT NULL
              CHECK (data_class IN ('documents', 'manifests', 'evidence-images', 'anchors')),
  CONSTRAINT storage_location_route_key UNIQUE (environment, data_class),
  CONSTRAINT storage_location_bucket_key UNIQUE (endpoint, bucket)
);

GRANT SELECT ON public.storage_location TO app_api, app_worker, app_seal;

RESET ROLE;
