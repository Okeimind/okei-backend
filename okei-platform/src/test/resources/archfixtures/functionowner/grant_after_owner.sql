-- Isca: depois da troca de dono, o REVOKE e o GRANT dependem de quem migra herdar o novo dono.
CREATE FUNCTION public.bait_function(p_id uuid) RETURNS integer LANGUAGE sql AS 'SELECT 1';
ALTER FUNCTION public.bait_function(uuid) OWNER TO app_bootstrap;
REVOKE ALL ON FUNCTION public.bait_function(uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION bait_function(uuid)
  TO app_worker;
