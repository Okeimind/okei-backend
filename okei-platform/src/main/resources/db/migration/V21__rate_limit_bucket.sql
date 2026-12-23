-- Estado dos baldes do limite de requisições da API, compartilhado por todas as instâncias do
-- papel api. Descrito em docs/dev/rate-limit.md.
--
-- Sem tenant e sem RLS: a linha guarda só o resumo HMAC-SHA256 que identifica o balde (32 bytes,
-- calculado com a chave de okei.api.rate-limit.bucket-key), o estado serializado pelo Bucket4j e
-- o instante a partir do qual o balde volta cheio. Nenhuma coluna traz organização, conta,
-- credencial ou endereço em claro.
--
-- O Bucket4j cria a linha com o estado nulo e grava o estado na transação seguinte, travando a
-- linha com SELECT ... FOR UPDATE. expires_at vem do Clock da aplicação na gravação do estado; a
-- linha vencida equivale a um balde cheio, e a limpeza em lote fica para um job do worker.
--
-- Só o app_api lê e grava. O resumo fica sem estatística do planejador.

SET LOCAL ROLE app_migrator;

CREATE TABLE public.rate_limit_bucket (
  key_hmac   bytea       PRIMARY KEY CHECK (octet_length(key_hmac) = 32),
  state      bytea,
  expires_at timestamptz
);

ALTER TABLE public.rate_limit_bucket ALTER COLUMN key_hmac SET STATISTICS 0;

GRANT SELECT, INSERT, UPDATE, DELETE ON public.rate_limit_bucket TO app_api;

RESET ROLE;
