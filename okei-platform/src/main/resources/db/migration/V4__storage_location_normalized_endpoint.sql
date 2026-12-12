-- Endpoint de storage_location só na forma normalizada.
--
-- A restrição UNIQUE (endpoint, bucket) compara texto. Com o CHECK da V3, https://h,
-- https://h/, https://h:443 e https://H passavam como endpoints diferentes e deixavam o mesmo
-- bucket em duas rotas. A partir desta migração o endpoint é gravado numa forma só:
--   esquema http ou https; host em minúsculas, só com letras, dígitos, hífen e ponto;
--   sem usuário nem senha; porta só quando não é a padrão do esquema (80 ou 443);
--   caminho opcional, sem barra no fim, sem query e sem fragmento.
--
-- Nenhuma migração grava rotas. Se uma linha existente estiver fora da forma, a migração falha
-- e a linha precisa ser corrigida pela configuração do ambiente antes.

SET LOCAL ROLE app_migrator;

ALTER TABLE public.storage_location
  DROP CONSTRAINT storage_location_endpoint_check,
  ADD CONSTRAINT storage_location_endpoint_check CHECK (
    endpoint ~ '^https?://[a-z0-9]([a-z0-9-]*[a-z0-9])?(\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)*(:[1-9][0-9]{0,4})?(/[A-Za-z0-9._~-]+)*$'
    AND endpoint !~ '^http://[^/]+:80(/|$)'
    AND endpoint !~ '^https://[^/]+:443(/|$)'
  );

RESET ROLE;
