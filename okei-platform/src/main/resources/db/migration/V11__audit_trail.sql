-- Trilha encadeada do módulo audit, checkpoints da âncora e regra de estatísticas do planejador.
--
-- audit_chain guarda a cabeça de cada cadeia: o último seq e o último hash do escopo. A chave é
-- (environment, scope_type, scope_id). A cabeça de envelope referencia o envelope com o mesmo
-- tenant. Tipos de escopo:
--   envelope      a trilha de um envelope; account_id é a conta do envelope
--   account       a trilha da conta; scope_id = account_id
--   organization  a trilha da organização num ambiente; scope_id = organization_id e account_id
--                 nulo. account_id é nulo só neste escopo.
--
-- audit_event guarda os eventos, só de inserção. A unicidade é (environment, scope_type, scope_id,
-- seq). O hash é SHA-256 da JCS do evento sem o campo hash, calculado pela aplicação; o banco não
-- calcula JCS e confere só o encadeamento.
--
-- As duas são tabelas de tenant com a política padrão (docs/dev/tenant-isolation.md). A linha com
-- account_id nulo aparece só no escopo org da própria organização e do mesmo ambiente.
--
-- Gatilhos, todos SECURITY INVOKER, com search_path fixo e nomes qualificados. Quem insere ou
-- atualiza lê a cabeça e o evento pela própria RLS.
--   audit_event_immutable      recusa UPDATE, DELETE e TRUNCATE em audit_event, para todo papel
--   audit_event_chains         na inserção, só aceita seq = last_seq + 1 e prev_hash = last_hash
--                              da cabeça do escopo, com o mesmo tenant; sem cabeça, recusa
--   audit_event_head_covers    no COMMIT, recusa o evento que a cabeça não alcançou
--   audit_chain_guard          na criação, só last_seq = 0 e last_hash nulo; na atualização, só
--                              last_seq e last_hash mudam, de um em um, até um evento existente que
--                              encadeia; recusa DELETE e TRUNCATE
--
-- Quem tem a credencial do dono desliga os gatilhos. Esse atacante é o da âncora, e a detecção é
-- do verificador e da WORM.
--
-- audit_checkpoint e audit_checkpoint_leaf não têm dado de tenant e nascem sem grant para os papéis
-- de runtime. O environment separa a âncora de produção da do sandbox.
--
-- Estatísticas do planejador: coluna secreta, pseudonimizada ou com dado pessoal nasce com
-- SET STATISTICS 0; a coluna que já tem dado recebe também pg_clear_attribute_stats. O ANALYZE não
-- guarda amostra dela em pg_statistic, e pg_stats não a mostra a ninguém.

SET LOCAL ROLE app_migrator;

CREATE TABLE public.audit_chain (
  environment     text   NOT NULL CHECK (environment IN ('production', 'sandbox')),
  scope_type      text   NOT NULL CHECK (scope_type IN ('envelope', 'account', 'organization')),
  scope_id        uuid   NOT NULL,
  organization_id uuid   NOT NULL REFERENCES public.organization (id),
  account_id      uuid,
  last_seq        bigint NOT NULL DEFAULT 0 CHECK (last_seq >= 0),
  last_hash       text   CHECK (last_hash ~ '^[0-9a-f]{64}$'),
  -- O envelope do escopo envelope, nulo nos outros: a chave abaixo só confere a cabeça de envelope.
  envelope_id     uuid   GENERATED ALWAYS AS
                         (CASE WHEN scope_type = 'envelope' THEN scope_id END) STORED,
  CONSTRAINT audit_chain_pkey PRIMARY KEY (environment, scope_type, scope_id),
  CONSTRAINT audit_chain_account_fkey FOREIGN KEY (account_id, organization_id, environment)
    REFERENCES public.account (id, organization_id, environment),
  -- A cabeça de envelope aponta o envelope com o mesmo tenant: ninguém cria antes a cabeça de um
  -- envelope que não existe ou que é de outra conta. Os eventos herdam a ligação pelo gatilho de
  -- encadeamento, que exige o escopo e o tenant da cabeça.
  CONSTRAINT audit_chain_envelope_fkey
    FOREIGN KEY (envelope_id, account_id, organization_id, environment)
    REFERENCES public.envelope (id, account_id, organization_id, environment),
  CONSTRAINT audit_chain_account_scope_check
    CHECK ((account_id IS NULL) = (scope_type = 'organization')),
  CONSTRAINT audit_chain_scope_id_check
    CHECK (CASE scope_type
             WHEN 'organization' THEN scope_id = organization_id
             WHEN 'account'      THEN scope_id = account_id
             ELSE true
           END),
  CONSTRAINT audit_chain_empty_head_check CHECK ((last_seq = 0) = (last_hash IS NULL))
);

CREATE INDEX audit_chain_tenant_idx ON public.audit_chain (organization_id, account_id);

CREATE TABLE public.audit_event (
  environment     text        NOT NULL CHECK (environment IN ('production', 'sandbox')),
  scope_type      text        NOT NULL
                              CHECK (scope_type IN ('envelope', 'account', 'organization')),
  scope_id        uuid        NOT NULL,
  seq             bigint      NOT NULL CHECK (seq BETWEEN 1 AND 9007199254740991),
  organization_id uuid        NOT NULL REFERENCES public.organization (id),
  account_id      uuid,
  prev_hash       text        CHECK (prev_hash ~ '^[0-9a-f]{64}$'),
  hash            text        NOT NULL CHECK (hash ~ '^[0-9a-f]{64}$'),
  event_type      text        NOT NULL
                              CHECK (event_type ~ '^[a-z][a-z0-9_]{0,31}(\.[a-z][a-z0-9_]{0,31}){1,3}$'),
  occurred_at     timestamptz NOT NULL,
  actor_type      text        NOT NULL
                              CHECK (actor_type IN ('credential', 'panel_user', 'support_session',
                                                    'operator', 'signer', 'platform')),
  actor_id        text        NOT NULL CHECK (actor_id ~ '^[a-z0-9][a-z0-9._:-]{0,127}$'),
  on_behalf_of    uuid,
  payload         jsonb       NOT NULL CHECK (jsonb_typeof(payload) = 'object'),
  CONSTRAINT audit_event_pkey PRIMARY KEY (environment, scope_type, scope_id, seq),
  CONSTRAINT audit_event_account_fkey FOREIGN KEY (account_id, organization_id, environment)
    REFERENCES public.account (id, organization_id, environment),
  CONSTRAINT audit_event_account_scope_check
    CHECK ((account_id IS NULL) = (scope_type = 'organization')),
  CONSTRAINT audit_event_scope_id_check
    CHECK (CASE scope_type
             WHEN 'organization' THEN scope_id = organization_id
             WHEN 'account'      THEN scope_id = account_id
             ELSE true
           END),
  CONSTRAINT audit_event_first_seq_check CHECK ((seq = 1) = (prev_hash IS NULL)),
  CONSTRAINT audit_event_on_behalf_of_check
    CHECK (on_behalf_of IS NULL OR on_behalf_of = account_id)
);

CREATE INDEX audit_event_tenant_idx ON public.audit_event (organization_id, account_id);

-- O payload da trilha é pseudonimizado: nenhuma amostra dele vai para pg_statistic.
ALTER TABLE public.audit_event ALTER COLUMN payload SET STATISTICS 0;

ALTER TABLE public.audit_chain ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.audit_chain FORCE ROW LEVEL SECURITY;

CREATE POLICY tenant_isolation ON public.audit_chain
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

ALTER TABLE public.audit_event ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.audit_event FORCE ROW LEVEL SECURITY;

CREATE POLICY tenant_isolation ON public.audit_event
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

-- Imutabilidade de audit_event: nenhum papel altera, apaga ou esvazia a tabela.
CREATE FUNCTION public.audit_event_immutable()
  RETURNS trigger
  LANGUAGE plpgsql
  SECURITY INVOKER
  SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
  RAISE EXCEPTION USING ERRCODE = 'AT001', MESSAGE = 'audit events are append only';
END;
$$;

CREATE TRIGGER audit_event_immutable
  BEFORE UPDATE OR DELETE ON public.audit_event
  FOR EACH ROW EXECUTE FUNCTION public.audit_event_immutable();

CREATE TRIGGER audit_event_immutable_truncate
  BEFORE TRUNCATE ON public.audit_event
  FOR EACH STATEMENT EXECUTE FUNCTION public.audit_event_immutable();

-- Inserção em audit_event: o evento encadeia na cabeça do escopo, com o tenant da cabeça. A
-- cabeça é lida pela RLS de quem insere; cabeça invisível é cabeça ausente.
CREATE FUNCTION public.audit_event_chains()
  RETURNS trigger
  LANGUAGE plpgsql
  SECURITY INVOKER
  SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
  v_head record;
BEGIN
  SELECT c.last_seq, c.last_hash, c.organization_id, c.account_id
    INTO v_head
    FROM public.audit_chain c
   WHERE c.environment = NEW.environment
     AND c.scope_type = NEW.scope_type
     AND c.scope_id = NEW.scope_id;
  IF NOT FOUND
     OR NEW.seq IS DISTINCT FROM v_head.last_seq + 1
     OR NEW.prev_hash IS DISTINCT FROM v_head.last_hash
     OR NEW.organization_id IS DISTINCT FROM v_head.organization_id
     OR NEW.account_id IS DISTINCT FROM v_head.account_id THEN
    RAISE EXCEPTION USING ERRCODE = 'AT003', MESSAGE = 'audit event does not chain on the head';
  END IF;
  RETURN NEW;
END;
$$;

CREATE TRIGGER audit_event_chains
  BEFORE INSERT ON public.audit_event
  FOR EACH ROW EXECUTE FUNCTION public.audit_event_chains();

-- No COMMIT, a cabeça já alcançou o evento. Sem isso, um evento gravado sem avançar a cabeça
-- ficaria na tabela e travaria o append seguinte do escopo.
CREATE FUNCTION public.audit_event_head_covers()
  RETURNS trigger
  LANGUAGE plpgsql
  SECURITY INVOKER
  SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
  IF NOT EXISTS (
       SELECT 1
         FROM public.audit_chain c
        WHERE c.environment = NEW.environment
          AND c.scope_type = NEW.scope_type
          AND c.scope_id = NEW.scope_id
          AND c.last_seq >= NEW.seq) THEN
    RAISE EXCEPTION USING ERRCODE = 'AT004', MESSAGE = 'audit event is not covered by the head';
  END IF;
  RETURN NULL;
END;
$$;

CREATE CONSTRAINT TRIGGER audit_event_head_covers
  AFTER INSERT ON public.audit_event
  DEFERRABLE INITIALLY DEFERRED
  FOR EACH ROW EXECUTE FUNCTION public.audit_event_head_covers();

-- Cabeça da cadeia: nasce vazia, avança de um em um até um evento que encadeia e não é apagada.
CREATE FUNCTION public.audit_chain_guard()
  RETURNS trigger
  LANGUAGE plpgsql
  SECURITY INVOKER
  SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
  IF TG_OP = 'INSERT' THEN
    IF NEW.last_seq <> 0 OR NEW.last_hash IS NOT NULL THEN
      RAISE EXCEPTION USING ERRCODE = 'AT002', MESSAGE = 'audit chain head must start empty';
    END IF;
    RETURN NEW;
  END IF;
  IF TG_OP = 'UPDATE' THEN
    IF NEW.environment IS DISTINCT FROM OLD.environment
       OR NEW.scope_type IS DISTINCT FROM OLD.scope_type
       OR NEW.scope_id IS DISTINCT FROM OLD.scope_id
       OR NEW.organization_id IS DISTINCT FROM OLD.organization_id
       OR NEW.account_id IS DISTINCT FROM OLD.account_id
       OR NEW.last_seq IS DISTINCT FROM OLD.last_seq + 1
       OR NOT EXISTS (
            SELECT 1
              FROM public.audit_event e
             WHERE e.environment = OLD.environment
               AND e.scope_type = OLD.scope_type
               AND e.scope_id = OLD.scope_id
               AND e.seq = NEW.last_seq
               AND e.hash = NEW.last_hash
               AND e.prev_hash IS NOT DISTINCT FROM OLD.last_hash) THEN
      RAISE EXCEPTION USING ERRCODE = 'AT002', MESSAGE = 'audit chain head can only advance to the next event';
    END IF;
    RETURN NEW;
  END IF;
  RAISE EXCEPTION USING ERRCODE = 'AT002', MESSAGE = 'audit chain heads are never removed';
END;
$$;

CREATE TRIGGER audit_chain_guard
  BEFORE INSERT OR UPDATE OR DELETE ON public.audit_chain
  FOR EACH ROW EXECUTE FUNCTION public.audit_chain_guard();

CREATE TRIGGER audit_chain_guard_truncate
  BEFORE TRUNCATE ON public.audit_chain
  FOR EACH STATEMENT EXECUTE FUNCTION public.audit_chain_guard();

-- Papéis que chamam o append: leem e criam cabeças, atualizam só as duas colunas da cabeça (o
-- SELECT ... FOR UPDATE exige UPDATE em alguma coluna) e só inserem e leem eventos. O app_validator
-- fica de fora.
GRANT SELECT, INSERT ON public.audit_chain TO app_api, app_worker, app_seal;
GRANT UPDATE (last_seq, last_hash) ON public.audit_chain TO app_api, app_worker, app_seal;
GRANT SELECT, INSERT ON public.audit_event TO app_api, app_worker, app_seal;

-- Checkpoints da âncora, um por ambiente, com id contíguo em cada ambiente.
CREATE TABLE public.audit_checkpoint (
  environment          text        NOT NULL CHECK (environment IN ('production', 'sandbox')),
  id                   bigint      NOT NULL CHECK (id >= 1),
  created_at           timestamptz NOT NULL,
  leaf_count           integer     NOT NULL CHECK (leaf_count >= 0),
  merkle_root          text        NOT NULL CHECK (merkle_root ~ '^[0-9a-f]{64}$'),
  prev_checkpoint_hash text        CHECK (prev_checkpoint_hash ~ '^[0-9a-f]{64}$'),
  checkpoint_hash      text        NOT NULL CHECK (checkpoint_hash ~ '^[0-9a-f]{64}$'),
  tsa_token            bytea       NOT NULL,
  tsa_gen_time         timestamptz NOT NULL,
  worm_key             text        NOT NULL CHECK (char_length(worm_key) BETWEEN 1 AND 1024),
  worm_version_id      text        NOT NULL CHECK (char_length(worm_version_id) BETWEEN 1 AND 1024),
  CONSTRAINT audit_checkpoint_pkey PRIMARY KEY (environment, id),
  CONSTRAINT audit_checkpoint_prev_check CHECK ((id = 1) = (prev_checkpoint_hash IS NULL))
);

-- Folhas de cada checkpoint: a cabeça de um escopo (id opaco), sem dado de tenant.
CREATE TABLE public.audit_checkpoint_leaf (
  environment   text   NOT NULL CHECK (environment IN ('production', 'sandbox')),
  checkpoint_id bigint NOT NULL,
  leaf_index    integer NOT NULL CHECK (leaf_index >= 0),
  scope_type    text   NOT NULL CHECK (scope_type IN ('envelope', 'account', 'organization')),
  scope_id      uuid   NOT NULL,
  seq           bigint NOT NULL CHECK (seq >= 1),
  head_hash     text   NOT NULL CHECK (head_hash ~ '^[0-9a-f]{64}$'),
  proof         text[] NOT NULL CHECK (array_position(proof, NULL) IS NULL),
  CONSTRAINT audit_checkpoint_leaf_pkey PRIMARY KEY (environment, checkpoint_id, leaf_index),
  CONSTRAINT audit_checkpoint_leaf_scope_key
    UNIQUE (environment, checkpoint_id, scope_type, scope_id),
  CONSTRAINT audit_checkpoint_leaf_checkpoint_fkey FOREIGN KEY (environment, checkpoint_id)
    REFERENCES public.audit_checkpoint (environment, id)
);

CREATE INDEX audit_checkpoint_leaf_scope_idx
  ON public.audit_checkpoint_leaf (environment, scope_type, scope_id, seq);

-- Regra de estatísticas nas colunas que já existiam com dado: o hash do segredo da credencial e o
-- token de lease da fila. O SET STATISTICS 0 impede a coleta seguinte; pg_clear_attribute_stats
-- apaga a amostra que o ANALYZE já tinha guardado.
ALTER TABLE public.api_credential ALTER COLUMN secret_sha256 SET STATISTICS 0;
ALTER TABLE public.job ALTER COLUMN lease_token SET STATISTICS 0;

DO $$
BEGIN
  PERFORM pg_catalog.pg_clear_attribute_stats('public', 'api_credential', 'secret_sha256', false);
  PERFORM pg_catalog.pg_clear_attribute_stats('public', 'job', 'lease_token', false);
END
$$;

RESET ROLE;
