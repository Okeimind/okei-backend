-- Registro de idempotência do módulo idempotency: uma linha por POST repetível que já produziu
-- efeito, gravada na mesma transação do efeito. Descrito em docs/dev/idempotencia.md.
--
-- idempotency_record é tabela de tenant com a política padrão (docs/dev/tenant-isolation.md). As
-- colunas de tenant são as do escopo em que a requisição rodou: account_id nulo no escopo org e a
-- conta no escopo account, inclusive quando a credencial de organização age numa conta-alvo. Assim
-- a linha passa pela política na própria transação do negócio. A chave composta para account não
-- confere a linha com conta nula (MATCH SIMPLE), e por isso organization_id também referencia
-- organization.
--
-- O dono da chave é a credencial autenticada: owner_type account com owner_id igual à conta da
-- credencial, ou owner_type organization com owner_id igual à organização. A unicidade é por
-- ambiente, dono, método, modelo da rota e chave.
--
-- Nenhuma coluna guarda corpo de requisição nem de resposta. request_sha256 é o SHA-256 do pedido
-- em forma canônica. A repetição relê o recurso por resource_id. Não existe estado intermediário:
-- a linha só existe depois do commit do efeito.
--
-- A chave escolhida pelo integrador não é guardada: idempotency_key_sha256 é o SHA-256 dela, 32
-- bytes. A aplicação confere o formato da chave antes do banco (1 a 255 caracteres imprimíveis do
-- ASCII). Os dois hashes ficam sem estatística do planejador.
--
-- created_at e expires_at vêm do Clock da aplicação, sem DEFAULT do relógio do banco. A validade é
-- de 24 horas, fixada também no CHECK: mudar o prazo exige migração. A limpeza dos registros
-- vencidos é de um job do worker.

SET LOCAL ROLE app_migrator;

CREATE TABLE public.idempotency_record (
  id              uuid        PRIMARY KEY,
  organization_id uuid        NOT NULL REFERENCES public.organization (id),
  account_id      uuid,
  environment     text        NOT NULL CHECK (environment IN ('production', 'sandbox')),
  owner_type      text        NOT NULL CHECK (owner_type IN ('organization', 'account')),
  owner_id        uuid        NOT NULL,
  method          text        NOT NULL CHECK (method = 'POST'),
  route           text        NOT NULL CHECK (char_length(route) BETWEEN 2 AND 512
                                              AND route LIKE '/%'),
  idempotency_key_sha256 bytea NOT NULL CHECK (octet_length(idempotency_key_sha256) = 32),
  request_sha256  bytea       NOT NULL CHECK (octet_length(request_sha256) = 32),
  resource_type   text        NOT NULL CHECK (resource_type ~ '^[a-z][a-z0-9_]{0,62}$'),
  resource_id     uuid        NOT NULL,
  status_http     smallint    NOT NULL CHECK (status_http BETWEEN 200 AND 299),
  created_at      timestamptz NOT NULL,
  expires_at      timestamptz NOT NULL,
  CONSTRAINT idempotency_record_account_fkey FOREIGN KEY (account_id, organization_id, environment)
    REFERENCES public.account (id, organization_id, environment),
  -- Dono de conta: a própria conta da linha. Dono organização: a organização da linha, com a conta
  -- do escopo (nula no escopo org).
  CONSTRAINT idempotency_record_owner_check CHECK (
    (owner_type = 'account' AND account_id IS NOT NULL AND owner_id = account_id)
    OR (owner_type = 'organization' AND owner_id = organization_id)),
  CONSTRAINT idempotency_record_validity_check
    CHECK (expires_at = created_at + interval '24 hours')
);

CREATE UNIQUE INDEX idempotency_record_key
  ON public.idempotency_record
     (environment, owner_type, owner_id, method, route, idempotency_key_sha256);
CREATE INDEX idempotency_record_tenant_idx ON public.idempotency_record (organization_id, account_id);

-- Hash do pedido e hash da chave sem estatística do planejador: com o alvo 0, o ANALYZE não guarda
-- amostra dos valores em pg_statistic.
ALTER TABLE public.idempotency_record ALTER COLUMN request_sha256 SET STATISTICS 0;
ALTER TABLE public.idempotency_record ALTER COLUMN idempotency_key_sha256 SET STATISTICS 0;

ALTER TABLE public.idempotency_record ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.idempotency_record FORCE ROW LEVEL SECURITY;

CREATE POLICY tenant_isolation ON public.idempotency_record
  USING (
    NULLIF(current_setting('app.xact_id', true), '') = pg_current_xact_id_if_assigned()::text
    AND environment = NULLIF(current_setting('app.env', true), '')
    AND organization_id = NULLIF(current_setting('app.org_id', true), '')::uuid
    AND CASE NULLIF(current_setting('app.scope', true), '')
          WHEN 'org'     THEN true
          WHEN 'account' THEN account_id = NULLIF(current_setting('app.account_id', true), '')::uuid
          ELSE false
        END)
  WITH CHECK (
    NULLIF(current_setting('app.xact_id', true), '') = pg_current_xact_id_if_assigned()::text
    AND environment = NULLIF(current_setting('app.env', true), '')
    AND organization_id = NULLIF(current_setting('app.org_id', true), '')::uuid
    AND CASE NULLIF(current_setting('app.scope', true), '')
          WHEN 'org'     THEN true
          WHEN 'account' THEN account_id = NULLIF(current_setting('app.account_id', true), '')::uuid
          ELSE false
        END);

-- A API lê, grava e troca o registro vencido; nenhuma linha muda depois de gravada. O worker lê e
-- apaga os vencidos. app_seal e app_validator ficam sem acesso.
GRANT SELECT, INSERT, DELETE ON public.idempotency_record TO app_api;
GRANT SELECT, DELETE ON public.idempotency_record TO app_worker;

RESET ROLE;
