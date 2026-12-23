-- Outbox do módulo webhooks: uma linha por evento de tipo de webhook gravado na trilha, na mesma
-- transação do negócio e da trilha. Descrito em docs/dev/outbox.md.
--
-- outbox_event é tabela de tenant com a política padrão (docs/dev/tenant-isolation.md). Todo evento
-- pertence a um envelope de uma conta: account_id e envelope_id são NOT NULL, e evento de conta, de
-- credencial ou de organização não tem linha aqui.
--
-- event_id é UUIDv7 gerado pela aplicação, conferido pelo CHECK de versão e de variante. sequence é
-- o seq da trilha do envelope para o mesmo evento: cresce por envelope e tem lacunas onde a trilha
-- gravou evento que não é de webhook. A unicidade de (envelope_id, sequence) impede dois eventos de
-- outbox para o mesmo evento de trilha.
--
-- O trio de tenant da linha é o do envelope: a chave estrangeira composta para envelope (id,
-- account_id, organization_id, environment) recusa envelope de outra conta, de outra organização
-- ou de outro ambiente, e a chave composta para account fecha o trio com a conta.
--
-- O payload tem só ids, status, canal e destino mascarado, com teto de 4096 bytes no texto do
-- jsonb, e fica sem estatística do planejador (destino mascarado). created_at vem do Clock da
-- aplicação, sem DEFAULT do relógio do banco. dispatched_at nasce nulo; nenhum papel de runtime
-- grava nem altera a coluna nesta versão.

SET LOCAL ROLE app_migrator;

CREATE TABLE public.outbox_event (
  event_id        uuid        PRIMARY KEY,
  organization_id uuid        NOT NULL,
  account_id      uuid        NOT NULL,
  environment     text        NOT NULL CHECK (environment IN ('production', 'sandbox')),
  envelope_id     uuid        NOT NULL,
  sequence        bigint      NOT NULL,
  type            text        NOT NULL,
  payload         jsonb       NOT NULL,
  created_at      timestamptz NOT NULL,
  dispatched_at   timestamptz,
  -- Versão 7 no primeiro dígito do terceiro grupo e variante da RFC 9562 no quarto.
  CONSTRAINT outbox_event_event_id_check
    CHECK (substr(event_id::text, 15, 1) = '7'
           AND substr(event_id::text, 20, 1) IN ('8', '9', 'a', 'b')),
  CONSTRAINT outbox_event_sequence_check CHECK (sequence BETWEEN 1 AND 9007199254740991),
  CONSTRAINT outbox_event_type_check CHECK (type ~ '^[a-z][a-z0-9_]{0,31}\.[a-z][a-z0-9_]{0,31}$'),
  CONSTRAINT outbox_event_payload_check
    CHECK (jsonb_typeof(payload) = 'object' AND octet_length(payload::text) <= 4096),
  CONSTRAINT outbox_event_sequence_key UNIQUE (envelope_id, sequence),
  CONSTRAINT outbox_event_account_fkey FOREIGN KEY (account_id, organization_id, environment)
    REFERENCES public.account (id, organization_id, environment),
  CONSTRAINT outbox_event_envelope_fkey
    FOREIGN KEY (envelope_id, account_id, organization_id, environment)
    REFERENCES public.envelope (id, account_id, organization_id, environment)
);

CREATE INDEX outbox_event_tenant_idx ON public.outbox_event (organization_id, account_id);

-- Destino mascarado no payload: nenhuma amostra dele vai para pg_statistic.
ALTER TABLE public.outbox_event ALTER COLUMN payload SET STATISTICS 0;

ALTER TABLE public.outbox_event ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.outbox_event FORCE ROW LEVEL SECURITY;

CREATE POLICY tenant_isolation ON public.outbox_event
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

-- Os papéis que gravam trilha leem e inserem eventos, sem dispatched_at. Nenhum papel de runtime
-- altera, apaga ou esvazia a tabela. O app_validator fica sem acesso.
GRANT SELECT ON public.outbox_event TO app_api, app_worker, app_seal;
GRANT INSERT (event_id, organization_id, account_id, environment, envelope_id, sequence, type,
              payload, created_at)
  ON public.outbox_event TO app_api, app_worker, app_seal;

RESET ROLE;
