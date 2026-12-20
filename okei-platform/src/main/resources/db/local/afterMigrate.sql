-- Rotas de storage do ambiente local: as oito combinações de ambiente do tenant e classe de dado
-- apontam para os buckets que o SeaweedFS do compose.yaml cria. O endpoint vem do placeholder
-- okei_s3_endpoint do Flyway, que o perfil local liga à porta do S3 (OKEI_PORT_S3).
--
-- Este diretório entra no Flyway só pelo perfil local (application-local.yml). Nenhum outro perfil
-- e nenhum teste fora do ambiente local o lê; as rotas dos outros ambientes vêm da configuração
-- de cada um. O arquivo é um callback afterMigrate: roda depois de cada migrate, não entra no
-- histórico do Flyway e regrava as linhas a cada subida, pelos mesmos ids.

SET LOCAL ROLE app_migrator;

INSERT INTO public.storage_location (id, provider, endpoint, region, bucket, environment, data_class)
VALUES
  ('8d5f69cf-d3c2-41ec-a36b-242649c6fd1e', 'seaweedfs', '${okei_s3_endpoint}', 'us-east-1', 'okei-production-documents', 'production', 'documents'),
  ('6eac2c12-3302-4afa-8d4a-6499bfbf6d58', 'seaweedfs', '${okei_s3_endpoint}', 'us-east-1', 'okei-production-manifests', 'production', 'manifests'),
  ('3c665ec8-0028-4c80-bf7c-48921f3590ea', 'seaweedfs', '${okei_s3_endpoint}', 'us-east-1', 'okei-production-evidence-images', 'production', 'evidence-images'),
  ('45939b04-529f-4b3d-beb9-a3cb22b91066', 'seaweedfs', '${okei_s3_endpoint}', 'us-east-1', 'okei-production-anchors', 'production', 'anchors'),
  ('f0ae3b45-b2a3-4c9d-b041-560196be67ce', 'seaweedfs', '${okei_s3_endpoint}', 'us-east-1', 'okei-sandbox-documents', 'sandbox', 'documents'),
  ('00f07b38-4ae6-4ac6-86b1-1529564692bd', 'seaweedfs', '${okei_s3_endpoint}', 'us-east-1', 'okei-sandbox-manifests', 'sandbox', 'manifests'),
  ('4511b0de-2469-4a9f-83a9-b4da67697776', 'seaweedfs', '${okei_s3_endpoint}', 'us-east-1', 'okei-sandbox-evidence-images', 'sandbox', 'evidence-images'),
  ('fbe6bd58-cda4-41c1-9f41-3758605a3a9d', 'seaweedfs', '${okei_s3_endpoint}', 'us-east-1', 'okei-sandbox-anchors', 'sandbox', 'anchors')
ON CONFLICT (environment, data_class) DO UPDATE
   SET provider = EXCLUDED.provider,
       endpoint = EXCLUDED.endpoint,
       region = EXCLUDED.region,
       bucket = EXCLUDED.bucket;

RESET ROLE;
