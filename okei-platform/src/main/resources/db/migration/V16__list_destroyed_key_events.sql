-- Leitura sem tenant dos eventos de destruição de chave, para o item 3 do verificador de destruição.
--
-- list_destroyed_key_events(p_after, p_limit) devolve (key_ref, event_count) dos eventos
-- signer.key_destroyed de todos os tenants e dos dois ambientes, agrupados por key_ref, em ordem
-- de key_ref, depois de p_after (nulo = do início), com p_limit de 1 a 10.000; fora disso, AT005.
-- Não devolve tenant, signatário, instante nem motivo. Evento sem key_ref no payload não entra:
-- um grupo nulo no fim da página voltaria ao início como p_after nulo.
--
-- SECURITY DEFINER com dono app_bootstrap (BYPASSRLS), search_path fixo, nomes e operadores
-- qualificados e EXECUTE só para o app_worker, que roda o verificador. O app_bootstrap lê só as
-- duas colunas que o corpo usa.
--
-- O índice parcial pelo key_ref do payload, só no tipo signer.key_destroyed, sustenta a leitura em
-- ordem com LIMIT. Os dois ramos (com e sem p_after) deixam o plano genérico do plpgsql usar o
-- índice nas duas formas. O cast para uuid no índice faz o INSERT de um evento desse tipo com
-- key_ref fora da forma falhar (22P02); o catálogo da aplicação já confere a forma antes.
--
-- Estatísticas do planejador: o índice de expressão teria estatística própria do key_ref, que é
-- pseudônimo. A coluna do índice nasce com SET STATISTICS 0, como o payload.

SET LOCAL ROLE app_migrator;

CREATE INDEX audit_event_destroyed_key_ref_idx
  ON public.audit_event (((payload ->> 'key_ref')::uuid))
  WHERE event_type = 'signer.key_destroyed';

ALTER INDEX public.audit_event_destroyed_key_ref_idx ALTER COLUMN 1 SET STATISTICS 0;

CREATE FUNCTION public.list_destroyed_key_events(p_after uuid, p_limit integer)
  RETURNS TABLE (key_ref uuid, event_count bigint)
  LANGUAGE plpgsql
  STABLE
  SECURITY DEFINER
  SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
  IF p_limit IS NULL OR p_limit OPERATOR(pg_catalog.<) 1
     OR p_limit OPERATOR(pg_catalog.>) 10000 THEN
    RAISE EXCEPTION USING ERRCODE = 'AT005', MESSAGE = 'p_limit must be between 1 and 10000';
  END IF;
  IF p_after IS NULL THEN
    RETURN QUERY
      SELECT (e.payload OPERATOR(pg_catalog.->>) 'key_ref')::uuid,
             pg_catalog.count(*)
        FROM public.audit_event e
       WHERE e.event_type OPERATOR(pg_catalog.=) 'signer.key_destroyed'
         AND (e.payload OPERATOR(pg_catalog.->>) 'key_ref')::uuid IS NOT NULL
       GROUP BY 1
       ORDER BY 1
       LIMIT p_limit;
  ELSE
    RETURN QUERY
      SELECT (e.payload OPERATOR(pg_catalog.->>) 'key_ref')::uuid,
             pg_catalog.count(*)
        FROM public.audit_event e
       WHERE e.event_type OPERATOR(pg_catalog.=) 'signer.key_destroyed'
         AND (e.payload OPERATOR(pg_catalog.->>) 'key_ref')::uuid OPERATOR(pg_catalog.>) p_after
       GROUP BY 1
       ORDER BY 1
       LIMIT p_limit;
  END IF;
END;
$$;

RESET ROLE;

-- Fora do app_migrator: ele não é membro do app_bootstrap e não pode lhe passar a função.
GRANT SELECT (event_type, payload) ON public.audit_event TO app_bootstrap;

ALTER FUNCTION public.list_destroyed_key_events(uuid, integer) OWNER TO app_bootstrap;
REVOKE ALL ON FUNCTION public.list_destroyed_key_events(uuid, integer) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.list_destroyed_key_events(uuid, integer) TO app_worker;
