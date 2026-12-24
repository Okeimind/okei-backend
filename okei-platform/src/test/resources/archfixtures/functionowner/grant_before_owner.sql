-- Controle: a troca de dono é a última instrução sobre cada função.
SET LOCAL ROLE app_migrator;
CREATE FUNCTION public.bait_function(p_id uuid) RETURNS integer LANGUAGE sql AS 'SELECT 1';
CREATE FUNCTION public.other_function() RETURNS integer LANGUAGE sql AS 'SELECT 1';
REVOKE ALL ON FUNCTION public.bait_function(uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.bait_function(uuid) TO app_worker;
RESET ROLE;
ALTER FUNCTION public.bait_function(uuid) OWNER TO app_bootstrap;
-- Outra função, ainda do app_migrator.
GRANT EXECUTE ON FUNCTION public.other_function() TO app_worker;
