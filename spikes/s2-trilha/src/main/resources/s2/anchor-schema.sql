-- Checkpoints da âncora do spike S2. Aplicado pelo administrador depois de trail-schema.sql.
--
-- As tabelas de checkpoint não têm dado de tenant: guardam o escopo (id opaco), o seq e o hash
-- de cada cabeça ancorada. Quem escreve é o app_worker, sem contexto de tenant. A única leitura
-- das cabeças sem contexto é list_advanced_heads(), SECURITY DEFINER com dono app_bootstrap,
-- que devolve só escopo, seq e hash das cabeças que avançaram desde o último checkpoint.
--
-- O id do checkpoint é atribuído pelo checkpointer como o último id + 1, sob uma trava
-- consultiva, e os ids ficam contíguos: um checkpoint apagado no meio deixa um buraco visível.
--
-- Os checkpoints são encadeados: checkpoint_hash é o SHA-256 da JCS do cabeçalho (id,
-- prev_checkpoint_hash, merkle_root, leaf_count, created_at), e é ele que a TSA carimba.
-- prev_checkpoint_hash é o checkpoint_hash do anterior, nulo só no primeiro. O checkpoint de
-- batimento tem zero folhas e a raiz da lista vazia. worm_key e worm_version_id apontam o objeto
-- gravado antes na WORM; ficam nulos só nos checkpoints gravados sem a WORM, que existem apenas
-- como controle dos testes.

SET ROLE app_migrator;

CREATE TABLE audit_checkpoint (
  id                   bigint PRIMARY KEY CHECK (id >= 1),
  created_at           timestamptz NOT NULL,
  prev_checkpoint_hash text CHECK (prev_checkpoint_hash ~ '^[0-9a-f]{64}$'),
  leaf_count           integer NOT NULL CHECK (leaf_count >= 0),
  merkle_root          text NOT NULL CHECK (merkle_root ~ '^[0-9a-f]{64}$'),
  checkpoint_hash      text NOT NULL CHECK (checkpoint_hash ~ '^[0-9a-f]{64}$'),
  tsa_token            bytea NOT NULL,
  tsa_gen_time         timestamptz NOT NULL,
  worm_key             text,
  worm_version_id      text,
  CHECK ((id = 1) = (prev_checkpoint_hash IS NULL)),
  CHECK ((worm_key IS NULL) = (worm_version_id IS NULL))
);

CREATE TABLE audit_checkpoint_leaf (
  checkpoint_id bigint NOT NULL REFERENCES audit_checkpoint (id),
  leaf_index    integer NOT NULL CHECK (leaf_index >= 0),
  scope         text NOT NULL,
  seq           bigint NOT NULL CHECK (seq >= 1),
  head_hash     text NOT NULL CHECK (head_hash ~ '^[0-9a-f]{64}$'),
  proof         text[] NOT NULL,
  PRIMARY KEY (checkpoint_id, leaf_index),
  UNIQUE (checkpoint_id, scope)
);

CREATE INDEX audit_checkpoint_leaf_scope_idx ON audit_checkpoint_leaf (scope, seq);

GRANT SELECT, INSERT ON audit_checkpoint, audit_checkpoint_leaf TO app_worker;

CREATE FUNCTION public.list_advanced_heads()
  RETURNS TABLE (scope text, seq bigint, hash text)
  LANGUAGE sql
  STABLE
  SECURITY DEFINER
  SET search_path = pg_catalog, pg_temp
AS $$
  SELECT c.scope, c.last_seq, c.last_hash
    FROM public.audit_chain c
   WHERE c.last_seq > COALESCE(
           (SELECT max(l.seq) FROM public.audit_checkpoint_leaf l WHERE l.scope = c.scope), 0)
$$;

RESET ROLE;

-- O app_migrator não pode passar a função ao app_bootstrap; o administrador troca o dono e
-- concede o que o corpo lê.
ALTER FUNCTION public.list_advanced_heads() OWNER TO app_bootstrap;
GRANT SELECT ON public.audit_chain, public.audit_checkpoint_leaf TO app_bootstrap;
REVOKE ALL ON FUNCTION public.list_advanced_heads() FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.list_advanced_heads() TO app_worker;

-- Conferência das folhas de um checkpoint regravado a partir da WORM: o hash gravado do evento no
-- seq da folha, no escopo dela. Como list_advanced_heads(), devolve só o hash, sem dado de tenant.
SET ROLE app_migrator;

CREATE FUNCTION public.event_hash_at(p_scope text, p_seq bigint)
  RETURNS text
  LANGUAGE sql
  STABLE
  SECURITY DEFINER
  SET search_path = pg_catalog, pg_temp
AS $$
  SELECT e.hash FROM public.audit_event e WHERE e.scope = p_scope AND e.seq = p_seq
$$;

RESET ROLE;

ALTER FUNCTION public.event_hash_at(text, bigint) OWNER TO app_bootstrap;
GRANT SELECT ON public.audit_event TO app_bootstrap;
REVOKE ALL ON FUNCTION public.event_hash_at(text, bigint) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.event_hash_at(text, bigint) TO app_worker;
