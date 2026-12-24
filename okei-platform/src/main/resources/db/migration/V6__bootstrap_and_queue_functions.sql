-- Estado da fila de jobs só por função, com token de lease.
--
-- Até a V5, app_worker e app_seal tinham UPDATE nas colunas de estado de job e podiam, com SQL
-- direto no contexto da conta do job, gravar o lease no passado e reivindicar de novo um job que
-- outro worker ainda rodava. Esta migração:
--
--   - cria o papel app_queue (NOLOGIN, sem BYPASSRLS), dono das funções de transição;
--   - acrescenta a job a coluna lease_token, que a claim_jobs grava a cada reivindicação e devolve
--     só a quem reivindicou;
--   - recria a claim_jobs com o token no retorno (mesma assinatura, outro tipo de retorno);
--   - tira de app_worker e app_seal o SELECT de tabela e todo UPDATE em job, e devolve o SELECT
--     por coluna, sem o token;
--   - cria complete_job, reschedule_job e fail_job, que mudam a linha só com o job em execução e
--     o token certo, e só no escopo account.
--
-- As funções de transição não são exceção à RLS: o dono app_queue não tem BYPASSRLS e a tabela é
-- FORCE, então a política continua filtrando pelo contexto que quem chama abriu na transação. Sem
-- contexto, ou com o contexto de outra conta, elas mudam zero linhas e devolvem false.
--
-- Mensagens de erro das funções são fixas, sem dado de tenant e sem o token.
--
-- Tetos de tempo: o lease da claim_jobs e o atraso da reschedule_job são conferidos pelo instante
-- resultante, nunca pela comparação de intervalos. A comparação de intervalos conta o mês como 30
-- dias e o ano como 360, e a soma a um timestamptz usa o calendário; com sinais misturados, um
-- intervalo "de 1 dia" pela comparação levaria o instante a anos de distância. O instante precisa
-- ficar depois de agora e no máximo 24 horas depois, com agora lido de clock_timestamp().
--
-- Aplicação: esta migração revoga o UPDATE de que o código anterior precisa e recria a
-- claim_jobs na mesma transação, sem passo intermediário. Ela se aplica com os workers e o selo
-- parados e a fila drenada. Job em execução com lease vencido (o worker morreu ou foi parado no
-- meio) volta a pending aqui mesmo; job em execução com lease ainda válido faz a migração recusar.

-- Trava job até o fim da migração. Com lock_timeout, a migração não fica parada atrás de uma
-- transação longa nem enfileira as outras sessões atrás dela: desiste em 5 segundos com erro.
SET LOCAL lock_timeout = '5s';

DO $$
BEGIN
  LOCK TABLE public.job IN ACCESS EXCLUSIVE MODE;
EXCEPTION WHEN lock_not_available THEN
  RAISE EXCEPTION USING
    ERRCODE = 'JQ004',
    MESSAGE = 'could not lock table job within 5 seconds: another session is using the job'
              || ' queue',
    HINT = 'stop the worker and seal instances and any session that reads or writes job, then'
           || ' apply the migration again';
END
$$;

-- O administrador que aplica as migrações tem BYPASSRLS (V1) e vê todas as linhas. Pelo relógio
-- do banco, o job com lease vencido volta à fila, com o mesmo número de tentativas (a próxima
-- reivindicação conta outra, como contaria ao pegá-lo com o lease vencido) e com last_error
-- registrando o lease vencido. A quantidade vai para o log da migração.
DO $$
DECLARE
  v_now timestamptz := pg_catalog.clock_timestamp();
  v_released integer;
BEGIN
  UPDATE public.job
     SET status = 'pending',
         lease_until = NULL,
         last_error = 'lease expired'
   WHERE status = 'running'
     AND lease_until <= v_now;
  GET DIAGNOSTICS v_released = ROW_COUNT;
  IF v_released > 0 THEN
    RAISE NOTICE 'returned % jobs in status running with an expired lease to pending',
      v_released;
  END IF;

  IF EXISTS (SELECT 1 FROM public.job WHERE status = 'running') THEN
    RAISE EXCEPTION USING
      ERRCODE = 'JQ003',
      MESSAGE = 'job workers must be stopped and drained before this migration:'
                || ' there are jobs in status running with a valid lease',
      HINT = 'stop the worker and seal instances, wait for the running jobs to finish or for'
             || ' their lease to expire, then apply the migration again';
  END IF;
END
$$;

-- O papel é objeto do cluster. O bloco segue o da V1: cria o papel que falta, recusa o que tem
-- atributo ou filiação a mais e dá, com aviso, o atributo que falta.
DO $$
DECLARE
  expected    record;
  actual      record;
  excess      text;
  memberships text;
  clauses     text;
BEGIN
  FOR expected IN
    SELECT * FROM (VALUES
      ('app_queue', false, false, ARRAY[]::text[])
    ) AS role (name, can_login, bypass_rls, member_of)
  LOOP
    BEGIN
      EXECUTE format('CREATE ROLE %I', expected.name)
        || CASE WHEN expected.can_login THEN ' LOGIN' ELSE '' END
        || CASE WHEN expected.bypass_rls THEN ' BYPASSRLS' ELSE '' END;
    EXCEPTION WHEN duplicate_object OR unique_violation THEN
      NULL;
    END;
    SELECT rolsuper, rolreplication, rolcanlogin, rolcreatedb, rolcreaterole, rolbypassrls
      INTO actual
      FROM pg_catalog.pg_roles
     WHERE rolname = expected.name;
    SELECT pg_catalog.string_agg(attribute.name, ', ' ORDER BY attribute.name)
      INTO excess
      FROM (VALUES
        ('SUPERUSER', actual.rolsuper),
        ('REPLICATION', actual.rolreplication),
        ('BYPASSRLS', actual.rolbypassrls AND NOT expected.bypass_rls),
        ('CREATEROLE', actual.rolcreaterole),
        ('CREATEDB', actual.rolcreatedb),
        ('LOGIN', actual.rolcanlogin AND NOT expected.can_login)
      ) AS attribute (name, present)
     WHERE attribute.present;
    IF excess IS NOT NULL THEN
      RAISE EXCEPTION 'role % has the % attribute; remove it before this migration',
        expected.name, excess;
    END IF;
    SELECT pg_catalog.string_agg(granted.rolname, ', ' ORDER BY granted.rolname)
      INTO memberships
      FROM pg_catalog.pg_auth_members m
      JOIN pg_catalog.pg_roles granted ON granted.oid = m.roleid
      JOIN pg_catalog.pg_roles member ON member.oid = m.member
     WHERE member.rolname = expected.name
       AND granted.rolname <> ALL (expected.member_of);
    IF memberships IS NOT NULL THEN
      RAISE EXCEPTION 'role % is a member of %; remove the membership before this migration',
        expected.name, memberships;
    END IF;
    clauses := '';
    IF expected.can_login AND NOT actual.rolcanlogin THEN
      RAISE WARNING 'role % lacks the LOGIN attribute; this migration adds it', expected.name;
      clauses := clauses || ' LOGIN';
    END IF;
    IF expected.bypass_rls AND NOT actual.rolbypassrls THEN
      RAISE WARNING 'role % lacks the BYPASSRLS attribute; this migration adds it', expected.name;
      clauses := clauses || ' BYPASSRLS';
    END IF;
    IF clauses <> '' THEN
      EXECUTE format('ALTER ROLE %I', expected.name) || clauses;
    END IF;
  END LOOP;
END
$$;

-- A troca de dono das funções, no fim desta migração, e os REVOKE e GRANT depois dela pedem de quem
-- migra a filiação ao app_queue com herança, e do app_queue o CREATE no schema, como o
-- app_bootstrap na V1.
DO $$
BEGIN
  IF pg_catalog.pg_has_role(current_user, 'app_queue', 'MEMBER WITH ADMIN OPTION')
      OR NOT pg_catalog.pg_has_role(current_user, 'app_queue', 'SET')
      OR NOT pg_catalog.pg_has_role(current_user, 'app_queue', 'USAGE') THEN
    GRANT app_queue TO CURRENT_USER WITH SET TRUE, INHERIT TRUE;
  END IF;
END
$$;

GRANT CREATE ON SCHEMA public TO app_queue;

-- A claim_jobs muda de tipo de retorno, o que pede DROP e CREATE. Só o dono (app_bootstrap) ou o
-- administrador a removem.
DROP FUNCTION public.claim_jobs(text, integer, interval);

SET LOCAL ROLE app_migrator;

-- Token da reivindicação em curso. Só existe com o job em execução; toda transição o apaga.
-- Um job que já estava em execução antes desta migração fica sem token: nenhuma função de
-- transição o aceita, e ele volta à fila quando o lease vence.
ALTER TABLE public.job ADD COLUMN lease_token uuid;
ALTER TABLE public.job
  ADD CONSTRAINT job_lease_token_only_while_running
  CHECK (status = 'running' OR lease_token IS NULL);

-- REVOKE de tabela também tira os privilégios por coluna. O SELECT volta por coluna, sem o
-- token, e nenhum UPDATE volta: o estado do job muda só pelas funções abaixo.
REVOKE SELECT, UPDATE ON public.job FROM app_worker, app_seal;
GRANT SELECT (id, organization_id, account_id, environment, type, payload, status, attempts,
              max_attempts, run_at, lease_until, last_error, created_at, finished_at)
  ON public.job TO app_worker, app_seal;

-- Reivindica até p_limit jobs do tipo pedido, como na V2, e grava em cada um um token de lease
-- novo, aleatório (gen_random_uuid, versão 4). Devolve só o id do job, a identificação do tenant,
-- o número da tentativa e o token.
-- SECURITY DEFINER com dono app_bootstrap (BYPASSRLS); search_path fixo e nomes qualificados.
CREATE FUNCTION public.claim_jobs(
    p_type text,
    p_limit integer,
    p_lease interval)
  RETURNS TABLE (
    job_id uuid,
    organization_id uuid,
    account_id uuid,
    environment text,
    attempt integer,
    lease_token uuid)
  LANGUAGE plpgsql
  VOLATILE
  SECURITY DEFINER
  SET search_path = pg_catalog, pg_temp
AS $$
#variable_conflict use_column
DECLARE
  v_now timestamptz := pg_catalog.clock_timestamp();
  v_until timestamptz;
BEGIN
  IF p_type IS NULL OR p_limit IS NULL OR p_limit < 1 OR p_limit > 1000 THEN
    RAISE EXCEPTION USING ERRCODE = 'JQ001', MESSAGE = 'invalid claim request';
  END IF;
  -- O teto vale para o instante: lease_until depois de agora e no máximo 24 horas depois.
  BEGIN
    v_until := v_now + p_lease;
  EXCEPTION WHEN datetime_field_overflow THEN
    v_until := NULL;
  END;
  IF p_lease IS NULL OR v_until IS NULL
      OR v_until <= v_now OR v_until > v_now + interval '24 hours' THEN
    RAISE EXCEPTION USING ERRCODE = 'JQ001', MESSAGE = 'invalid claim lease';
  END IF;

  RETURN QUERY
  WITH candidate AS (
    SELECT j.id
      FROM public.job j
     WHERE j.type = p_type
       AND ((j.status = 'pending' AND j.run_at <= v_now)
         OR (j.status = 'running' AND j.lease_until <= v_now))
     ORDER BY j.run_at, j.id
     LIMIT p_limit
     FOR UPDATE SKIP LOCKED
  )
  UPDATE public.job j
     SET status = 'running',
         attempts = j.attempts + 1,
         lease_until = v_until,
         lease_token = pg_catalog.gen_random_uuid()
    FROM candidate c
   WHERE j.id = c.id
  RETURNING j.id, j.organization_id, j.account_id, j.environment, j.attempts, j.lease_token;
END;
$$;

-- Conclui o job. Muda a linha só no escopo account, com o job em execução e o token da
-- reivindicação; devolve se mudou. p_finished_at vem do Clock da aplicação e só registra.
CREATE FUNCTION public.complete_job(
    p_job_id uuid,
    p_lease_token uuid,
    p_finished_at timestamptz)
  RETURNS boolean
  LANGUAGE plpgsql
  VOLATILE
  SECURITY DEFINER
  SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
  v_changed integer;
BEGIN
  IF p_finished_at IS NULL THEN
    RAISE EXCEPTION USING ERRCODE = 'JQ002', MESSAGE = 'invalid job transition';
  END IF;
  IF pg_catalog.current_setting('app.scope', true) IS DISTINCT FROM 'account' THEN
    RETURN false;
  END IF;

  UPDATE public.job
     SET status = 'done',
         lease_until = NULL,
         lease_token = NULL,
         last_error = NULL,
         finished_at = p_finished_at
   WHERE id = p_job_id
     AND status = 'running'
     AND lease_token = p_lease_token;
  GET DIAGNOSTICS v_changed = ROW_COUNT;
  RETURN v_changed = 1;
END;
$$;

-- Devolve o job à fila para rodar depois de p_delay, pelo relógio do banco. O run_at resultante
-- precisa ficar depois de agora e no máximo 24 horas depois, o mesmo teto do lease da claim_jobs;
-- fora disso, erro sem mudar nada.
CREATE FUNCTION public.reschedule_job(
    p_job_id uuid,
    p_lease_token uuid,
    p_delay interval,
    p_error text)
  RETURNS boolean
  LANGUAGE plpgsql
  VOLATILE
  SECURITY DEFINER
  SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
  v_changed integer;
  v_now timestamptz;
  v_run_at timestamptz;
BEGIN
  -- O teto vale para o instante: run_at depois de agora e no máximo 24 horas depois. A primeira
  -- conferência recusa o atraso inválido antes de tocar a linha; a segunda, depois da trava,
  -- usa o relógio lido quando a linha já é desta transação.
  v_now := pg_catalog.clock_timestamp();
  BEGIN
    v_run_at := v_now + p_delay;
  EXCEPTION WHEN datetime_field_overflow THEN
    v_run_at := NULL;
  END;
  IF p_delay IS NULL OR v_run_at IS NULL
      OR v_run_at <= v_now OR v_run_at > v_now + interval '24 hours' THEN
    RAISE EXCEPTION USING ERRCODE = 'JQ002', MESSAGE = 'invalid reschedule delay';
  END IF;
  IF p_error IS NOT NULL AND pg_catalog.char_length(p_error) > 500 THEN
    RAISE EXCEPTION USING ERRCODE = 'JQ002', MESSAGE = 'invalid job error';
  END IF;
  IF pg_catalog.current_setting('app.scope', true) IS DISTINCT FROM 'account' THEN
    RETURN false;
  END IF;

  -- Trava a linha antes de ler o relógio: se outra sessão a segura, a espera não deixa o run_at
  -- no passado quando a trava chega.
  PERFORM 1
     FROM public.job
    WHERE id = p_job_id
      AND status = 'running'
      AND lease_token = p_lease_token
      FOR UPDATE;
  IF NOT FOUND THEN
    RETURN false;
  END IF;

  v_now := pg_catalog.clock_timestamp();
  BEGIN
    v_run_at := v_now + p_delay;
  EXCEPTION WHEN datetime_field_overflow THEN
    v_run_at := NULL;
  END;
  IF v_run_at IS NULL OR v_run_at <= v_now OR v_run_at > v_now + interval '24 hours' THEN
    RAISE EXCEPTION USING ERRCODE = 'JQ002', MESSAGE = 'invalid reschedule delay';
  END IF;

  UPDATE public.job
     SET status = 'pending',
         lease_until = NULL,
         lease_token = NULL,
         run_at = v_run_at,
         last_error = p_error
   WHERE id = p_job_id
     AND status = 'running'
     AND lease_token = p_lease_token;
  GET DIAGNOSTICS v_changed = ROW_COUNT;
  RETURN v_changed = 1;
END;
$$;

-- Encerra o job como falha definitiva. Mesmas condições da complete_job.
CREATE FUNCTION public.fail_job(
    p_job_id uuid,
    p_lease_token uuid,
    p_finished_at timestamptz,
    p_error text)
  RETURNS boolean
  LANGUAGE plpgsql
  VOLATILE
  SECURITY DEFINER
  SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
  v_changed integer;
BEGIN
  IF p_finished_at IS NULL THEN
    RAISE EXCEPTION USING ERRCODE = 'JQ002', MESSAGE = 'invalid job transition';
  END IF;
  IF p_error IS NOT NULL AND pg_catalog.char_length(p_error) > 500 THEN
    RAISE EXCEPTION USING ERRCODE = 'JQ002', MESSAGE = 'invalid job error';
  END IF;
  IF pg_catalog.current_setting('app.scope', true) IS DISTINCT FROM 'account' THEN
    RETURN false;
  END IF;

  UPDATE public.job
     SET status = 'failed',
         lease_until = NULL,
         lease_token = NULL,
         last_error = p_error,
         finished_at = p_finished_at
   WHERE id = p_job_id
     AND status = 'running'
     AND lease_token = p_lease_token;
  GET DIAGNOSTICS v_changed = ROW_COUNT;
  RETURN v_changed = 1;
END;
$$;

RESET ROLE;

-- Fora do app_migrator: ele não é membro do app_bootstrap nem do app_queue e não pode lhes passar
-- as funções. O app_bootstrap já tem SELECT e UPDATE (status, attempts, lease_until) da V2.
GRANT UPDATE (lease_token) ON public.job TO app_bootstrap;
ALTER FUNCTION public.claim_jobs(text, integer, interval) OWNER TO app_bootstrap;
REVOKE ALL ON FUNCTION public.claim_jobs(text, integer, interval) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.claim_jobs(text, integer, interval)
  TO app_worker, app_seal;

-- O app_queue lê só as colunas do WHERE e grava só as colunas de estado. A política de RLS não
-- pede privilégio nas colunas de tenant.
GRANT SELECT (id, status, lease_token) ON public.job TO app_queue;
GRANT UPDATE (status, run_at, lease_until, lease_token, last_error, finished_at)
  ON public.job TO app_queue;

ALTER FUNCTION public.complete_job(uuid, uuid, timestamptz) OWNER TO app_queue;
ALTER FUNCTION public.reschedule_job(uuid, uuid, interval, text) OWNER TO app_queue;
ALTER FUNCTION public.fail_job(uuid, uuid, timestamptz, text) OWNER TO app_queue;
REVOKE ALL ON FUNCTION public.complete_job(uuid, uuid, timestamptz) FROM PUBLIC;
REVOKE ALL ON FUNCTION public.reschedule_job(uuid, uuid, interval, text) FROM PUBLIC;
REVOKE ALL ON FUNCTION public.fail_job(uuid, uuid, timestamptz, text) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.complete_job(uuid, uuid, timestamptz) TO app_worker, app_seal;
GRANT EXECUTE ON FUNCTION public.reschedule_job(uuid, uuid, interval, text) TO app_worker, app_seal;
GRANT EXECUTE ON FUNCTION public.fail_job(uuid, uuid, timestamptz, text) TO app_worker, app_seal;
