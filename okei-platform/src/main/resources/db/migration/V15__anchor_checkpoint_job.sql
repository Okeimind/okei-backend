-- Job de checkpoint da âncora: grants do app_worker nas tabelas de checkpoint, gatilho de só
-- inserção nelas, parada persistente com reconhecimento e as duas funções de bootstrap que o job usa
-- para ler a trilha sem contexto de tenant.
--
-- audit_checkpoint e audit_checkpoint_leaf (V11) ganham SELECT e INSERT para o app_worker, o papel
-- do job. Nenhum papel de runtime tem UPDATE, DELETE nem TRUNCATE nelas, e o gatilho
-- audit_checkpoint_immutable recusa os três para todo papel, inclusive o dono e o administrador.
-- Quem tem a credencial do dono desliga o gatilho; quem detecta é a WORM.
--
-- audit_anchor_halt guarda a parada persistente de um ambiente: o motivo, de um conjunto fechado, o
-- id do checkpoint e o instante. audit_anchor_halt_ack guarda o reconhecimento de uma parada, com o
-- id do operador e o instante. O job grava e lê paradas e só lê reconhecimentos; o reconhecimento
-- entra pela credencial administrativa, pelo runbook. Uma parada vale enquanto não tiver
-- reconhecimento. Nenhuma das duas tem dado de tenant, e o gatilho audit_anchor_halt_immutable
-- recusa UPDATE, DELETE e TRUNCATE nas duas para todo papel.
--
-- Funções de bootstrap (SECURITY DEFINER, dono app_bootstrap, search_path fixo, nomes
-- qualificados, EXECUTE só para o app_worker). Devolvem só tipo e id do escopo, seq e hash, sempre
-- filtrados pelo ambiente pedido:
--   list_advanced_heads(p_environment)  cabeças do ambiente cujo (escopo, last_seq) não é folha de
--                                       nenhum checkpoint do mesmo ambiente
--   event_hash_at(p_environment, p_scope_type[], p_scope_id[], p_seq[])
--                                       hash gravado do evento em cada posição pedida, ou nulo; até
--                                       10.000 posições por chamada, com os três vetores do mesmo
--                                       tamanho

SET LOCAL ROLE app_migrator;

-- Checkpoints e folhas são só de inserção, para todo papel.
CREATE FUNCTION public.audit_checkpoint_immutable()
  RETURNS trigger
  LANGUAGE plpgsql
  SECURITY INVOKER
  SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
  RAISE EXCEPTION USING ERRCODE = 'AT005', MESSAGE = 'audit checkpoints are append only';
END;
$$;

CREATE TRIGGER audit_checkpoint_immutable
  BEFORE UPDATE OR DELETE ON public.audit_checkpoint
  FOR EACH ROW EXECUTE FUNCTION public.audit_checkpoint_immutable();

CREATE TRIGGER audit_checkpoint_immutable_truncate
  BEFORE TRUNCATE ON public.audit_checkpoint
  FOR EACH STATEMENT EXECUTE FUNCTION public.audit_checkpoint_immutable();

CREATE TRIGGER audit_checkpoint_leaf_immutable
  BEFORE UPDATE OR DELETE ON public.audit_checkpoint_leaf
  FOR EACH ROW EXECUTE FUNCTION public.audit_checkpoint_immutable();

CREATE TRIGGER audit_checkpoint_leaf_immutable_truncate
  BEFORE TRUNCATE ON public.audit_checkpoint_leaf
  FOR EACH STATEMENT EXECUTE FUNCTION public.audit_checkpoint_immutable();

GRANT SELECT, INSERT ON public.audit_checkpoint TO app_worker;
GRANT SELECT, INSERT ON public.audit_checkpoint_leaf TO app_worker;

-- Parada persistente da âncora, por ambiente. Motivos:
--   checkpoint_differs       o último do banco difere do objeto da mesma chave, ou o anterior do
--                            objeto que falta no banco não confere
--   checkpoints_missing      faltam no banco dois ou mais checkpoints do fim da WORM
--   database_ahead           o banco tem checkpoint que a WORM não tem
--   restored_leaf_mismatch   folha do checkpoint regravado da WORM diferente do hash do evento
--   extra_version            chave da WORM com mais de uma versão
--   worm_object_invalid      chave ou objeto da WORM fora do formato do checkpoint
CREATE TABLE public.audit_anchor_halt (
  environment   text        NOT NULL CHECK (environment IN ('production', 'sandbox')),
  id            uuid        NOT NULL DEFAULT pg_catalog.gen_random_uuid(),
  reason        text        NOT NULL
                            CHECK (reason IN ('checkpoint_differs', 'checkpoints_missing',
                                              'database_ahead', 'restored_leaf_mismatch',
                                              'extra_version', 'worm_object_invalid')),
  checkpoint_id bigint      NOT NULL CHECK (checkpoint_id >= 1),
  halted_at     timestamptz NOT NULL,
  CONSTRAINT audit_anchor_halt_pkey PRIMARY KEY (environment, id)
);

-- Reconhecimento de uma parada: uma linha por parada, com o id do operador e o instante.
CREATE TABLE public.audit_anchor_halt_ack (
  environment     text        NOT NULL CHECK (environment IN ('production', 'sandbox')),
  halt_id         uuid        NOT NULL,
  operator_id     uuid        NOT NULL,
  acknowledged_at timestamptz NOT NULL,
  CONSTRAINT audit_anchor_halt_ack_pkey PRIMARY KEY (environment, halt_id),
  CONSTRAINT audit_anchor_halt_ack_halt_fkey FOREIGN KEY (environment, halt_id)
    REFERENCES public.audit_anchor_halt (environment, id)
);

GRANT SELECT, INSERT ON public.audit_anchor_halt TO app_worker;
GRANT SELECT ON public.audit_anchor_halt_ack TO app_worker;

-- Paradas e reconhecimentos também são só de inserção, para todo papel: ninguém apaga a parada
-- nem troca o operador de um reconhecimento sem antes desligar o gatilho.
CREATE FUNCTION public.audit_anchor_halt_immutable()
  RETURNS trigger
  LANGUAGE plpgsql
  SECURITY INVOKER
  SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
  RAISE EXCEPTION USING ERRCODE = 'AT005', MESSAGE = 'anchor halts are append only';
END;
$$;

CREATE TRIGGER audit_anchor_halt_immutable
  BEFORE UPDATE OR DELETE ON public.audit_anchor_halt
  FOR EACH ROW EXECUTE FUNCTION public.audit_anchor_halt_immutable();

CREATE TRIGGER audit_anchor_halt_immutable_truncate
  BEFORE TRUNCATE ON public.audit_anchor_halt
  FOR EACH STATEMENT EXECUTE FUNCTION public.audit_anchor_halt_immutable();

CREATE TRIGGER audit_anchor_halt_ack_immutable
  BEFORE UPDATE OR DELETE ON public.audit_anchor_halt_ack
  FOR EACH ROW EXECUTE FUNCTION public.audit_anchor_halt_immutable();

CREATE TRIGGER audit_anchor_halt_ack_immutable_truncate
  BEFORE TRUNCATE ON public.audit_anchor_halt_ack
  FOR EACH STATEMENT EXECUTE FUNCTION public.audit_anchor_halt_immutable();

-- Cabeças do ambiente que nenhum checkpoint do mesmo ambiente ancorou: antijunção com a folha pelo
-- índice (environment, scope_type, scope_id, seq). Sem parâmetro de corte por instante: um evento
-- confirmado depois da leitura com instante anterior ficaria de fora.
CREATE FUNCTION public.list_advanced_heads(p_environment text)
  RETURNS TABLE (scope_type text, scope_id uuid, seq bigint, hash text)
  LANGUAGE sql
  STABLE
  SECURITY DEFINER
  SET search_path = pg_catalog, pg_temp
AS $$
  SELECT c.scope_type, c.scope_id, c.last_seq, c.last_hash
    FROM public.audit_chain c
   WHERE c.environment = p_environment
     AND c.last_seq > 0
     AND NOT EXISTS (
           SELECT 1
             FROM public.audit_checkpoint_leaf l
            WHERE l.environment = c.environment
              AND l.scope_type = c.scope_type
              AND l.scope_id = c.scope_id
              AND l.seq = c.last_seq)
$$;

-- Hash gravado do evento de cada posição pedida, na ordem dos vetores (ord começa em 1). Posição
-- sem evento devolve nulo. Vetor nulo, de tamanho diferente dos outros ou com mais de 10.000
-- posições é recusado.
CREATE FUNCTION public.event_hash_at(
    p_environment text,
    p_scope_type text[],
    p_scope_id uuid[],
    p_seq bigint[])
  RETURNS TABLE (ord integer, hash text)
  LANGUAGE plpgsql
  STABLE
  SECURITY DEFINER
  SET search_path = pg_catalog, pg_temp
AS $$
#variable_conflict use_column
DECLARE
  v_count integer := pg_catalog.cardinality(p_scope_type);
BEGIN
  IF p_environment IS NULL OR p_scope_type IS NULL OR p_scope_id IS NULL OR p_seq IS NULL
     OR v_count > 10000
     OR pg_catalog.cardinality(p_scope_id) <> v_count
     OR pg_catalog.cardinality(p_seq) <> v_count THEN
    RAISE EXCEPTION USING ERRCODE = 'AT006', MESSAGE = 'invalid event hash request';
  END IF;
  RETURN QUERY
    SELECT p.ord::integer, e.hash
      FROM ROWS FROM (pg_catalog.unnest(p_scope_type),
                      pg_catalog.unnest(p_scope_id),
                      pg_catalog.unnest(p_seq)) WITH ORDINALITY AS p (scope_type, scope_id, seq, ord)
      LEFT JOIN public.audit_event e
             ON e.environment = p_environment
            AND e.scope_type = p.scope_type
            AND e.scope_id = p.scope_id
            AND e.seq = p.seq
     ORDER BY p.ord;
END;
$$;

RESET ROLE;

-- Fora do app_migrator: ele não é membro do app_bootstrap e não pode lhe passar as funções. O
-- app_bootstrap lê só as colunas que os corpos usam.
GRANT SELECT (environment, scope_type, scope_id, last_seq, last_hash)
  ON public.audit_chain TO app_bootstrap;
GRANT SELECT (environment, scope_type, scope_id, seq)
  ON public.audit_checkpoint_leaf TO app_bootstrap;
GRANT SELECT (environment, scope_type, scope_id, seq, hash)
  ON public.audit_event TO app_bootstrap;

ALTER FUNCTION public.list_advanced_heads(text) OWNER TO app_bootstrap;
REVOKE ALL ON FUNCTION public.list_advanced_heads(text) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.list_advanced_heads(text) TO app_worker;

ALTER FUNCTION public.event_hash_at(text, text[], uuid[], bigint[]) OWNER TO app_bootstrap;
REVOKE ALL ON FUNCTION public.event_hash_at(text, text[], uuid[], bigint[]) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.event_hash_at(text, text[], uuid[], bigint[]) TO app_worker;
