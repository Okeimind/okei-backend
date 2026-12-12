-- Fila de jobs e trava das tarefas recorrentes, do módulo ops.
--
-- job: tabela de tenant com a política padrão (docs/dev/tenant-isolation.md). O payload
-- guarda só ids e dados não pessoais. Um job concluído ou com tentativas esgotadas fica na
-- tabela para análise; a limpeza por retenção vem depois.
--
-- claim_jobs: função de bootstrap. É a única leitura da fila sem contexto de tenant e
-- devolve só o id do job, a identificação do tenant e o número da tentativa. Quem executa
-- abre o contexto account do job com open_tenant_context antes de ler o payload.
--
-- Relógio da fila: run_at e lease_until são gravados com clock_timestamp() e a claim_jobs
-- os compara com o mesmo relógio, o do banco. Nenhum worker escolhe o instante que decide
-- se um job está livre; created_at e finished_at, que só registram, vêm do Clock da aplicação.
--
-- shedlock: trava das tarefas recorrentes; não tem dado de tenant.

SET LOCAL ROLE app_migrator;

CREATE TABLE public.job (
  id              uuid        PRIMARY KEY,
  organization_id uuid        NOT NULL,
  account_id      uuid        NOT NULL,
  environment     text        NOT NULL CHECK (environment IN ('production', 'sandbox')),
  type            text        NOT NULL CHECK (type ~ '^[a-z][a-z0-9_.-]{0,62}$'),
  payload         jsonb       NOT NULL DEFAULT '{}'::jsonb
                              CHECK (jsonb_typeof(payload) = 'object'),
  status          text        NOT NULL DEFAULT 'pending'
                              CHECK (status IN ('pending', 'running', 'done', 'failed')),
  attempts        integer     NOT NULL DEFAULT 0 CHECK (attempts >= 0),
  max_attempts    integer     NOT NULL CHECK (max_attempts >= 1),
  run_at          timestamptz NOT NULL,
  lease_until     timestamptz,
  last_error      text        CHECK (char_length(last_error) <= 500),
  created_at      timestamptz NOT NULL,
  finished_at     timestamptz,
  CHECK ((status = 'running') = (lease_until IS NOT NULL))
);

CREATE INDEX job_tenant_idx ON public.job (organization_id, account_id);
CREATE INDEX job_pending_idx ON public.job (type, run_at) WHERE status = 'pending';
CREATE INDEX job_running_idx ON public.job (type, lease_until) WHERE status = 'running';

ALTER TABLE public.job ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.job FORCE ROW LEVEL SECURITY;

CREATE POLICY tenant_isolation ON public.job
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

-- A API só enfileira: estado e tentativas ficam com os valores padrão.
GRANT INSERT (id, organization_id, account_id, environment, type, payload, max_attempts,
              run_at, created_at)
  ON public.job TO app_api;

-- Quem executa lê o job no contexto account dele e registra o resultado. As colunas de
-- tenant e o contador de tentativas ficam fora do UPDATE.
GRANT SELECT ON public.job TO app_worker, app_seal;
GRANT UPDATE (status, run_at, lease_until, last_error, finished_at)
  ON public.job TO app_worker, app_seal;

-- Reivindica até p_limit jobs do tipo pedido com FOR UPDATE SKIP LOCKED: os pendentes com
-- run_at vencido e os em execução com lease vencido (o worker que os tinha morreu ou
-- travou). Cada job reivindicado ganha uma tentativa e lease de p_lease a partir de agora.
-- "Agora" é o clock_timestamp() do banco, lido uma vez por chamada: quem chama não informa
-- o instante, e um worker com o relógio adiantado não pega job dentro do lease de outro nem
-- antes do run_at.
-- SECURITY DEFINER com dono app_bootstrap (BYPASSRLS); search_path fixo e nomes
-- qualificados, para nenhum objeto de outro schema ser resolvido no lugar dos daqui.
CREATE FUNCTION public.claim_jobs(
    p_type text,
    p_limit integer,
    p_lease interval)
  RETURNS TABLE (
    job_id uuid,
    organization_id uuid,
    account_id uuid,
    environment text,
    attempt integer)
  LANGUAGE plpgsql
  VOLATILE
  SECURITY DEFINER
  SET search_path = pg_catalog, pg_temp
AS $$
#variable_conflict use_column
DECLARE
  v_now timestamptz := clock_timestamp();
BEGIN
  IF p_type IS NULL OR p_limit IS NULL OR p_limit < 1 OR p_limit > 1000 THEN
    RAISE EXCEPTION USING ERRCODE = 'JQ001', MESSAGE = 'invalid claim request';
  END IF;
  IF p_lease IS NULL
      OR p_lease <= interval '0' OR p_lease > interval '1 day' THEN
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
         lease_until = v_now + p_lease
    FROM candidate c
   WHERE j.id = c.id
  RETURNING j.id, j.organization_id, j.account_id, j.environment, j.attempts;
END;
$$;

CREATE TABLE public.shedlock (
  name       varchar(64)  PRIMARY KEY,
  lock_until timestamptz  NOT NULL,
  locked_at  timestamptz  NOT NULL,
  locked_by  varchar(255) NOT NULL
);

GRANT SELECT, INSERT, UPDATE ON public.shedlock TO app_worker, app_seal;

RESET ROLE;

-- Fora do app_migrator: ele não é membro do app_bootstrap e não pode lhe passar a função.
GRANT SELECT, UPDATE (status, attempts, lease_until) ON public.job TO app_bootstrap;
ALTER FUNCTION public.claim_jobs(text, integer, interval) OWNER TO app_bootstrap;
REVOKE ALL ON FUNCTION public.claim_jobs(text, integer, interval) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.claim_jobs(text, integer, interval)
  TO app_worker, app_seal;
