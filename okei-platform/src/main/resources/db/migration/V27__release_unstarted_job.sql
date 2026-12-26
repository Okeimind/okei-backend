-- Devolução à fila do job reivindicado que não começou, sem gastar a tentativa.
--
-- release_job(p_job_id, p_lease_token) desfaz a reivindicação da claim_jobs: o job volta a pending,
-- sem lease e sem token, e a tentativa que a reivindicação somou é tirada, sem passar de zero para
-- baixo. run_at e last_error ficam como estavam: o job não falhou, e a vez dele na fila é a mesma.
--
-- Mesmas condições da complete_job: só no escopo account, com o job em execução e o token da
-- reivindicação; devolve se mudou a linha. Num só UPDATE, a segunda de duas devoluções simultâneas
-- espera a primeira, lê a linha já sem o token e não tira outra tentativa.
--
-- O banco não sabe se o tratador já começou: quem chama só devolve o job que não começou. Se um job
-- começado for devolvido por engano, o token dele deixa de valer, a complete_job devolve falso e a
-- transação do tratador é desfeita.
--
-- O lease vencido de um job que ninguém reivindicou de novo não impede a devolução: o token ainda é
-- o da linha.
--
-- Passar a função ao app_queue exige de quem migra o SET sobre ele. Quem criou o papel na V6 já o
-- tem. Se foi um superusuário que criou, a concessão é pré-condição do ambiente, e sem ela a
-- migração falha aqui, antes de criar qualquer coisa. Um superusuário passa.

DO $$
BEGIN
  IF NOT pg_catalog.pg_has_role(current_user, 'app_queue', 'SET') THEN
    RAISE EXCEPTION 'role % lacks the SET option on role app_queue; grant it before this migration',
      current_user
      USING HINT = pg_catalog.format(
        'a superuser or a role with ADMIN on app_queue runs: '
          || 'GRANT app_queue TO %I WITH SET TRUE, INHERIT TRUE; '
          || 'see docs/dev/implantacao-das-migracoes.md',
        current_user);
  END IF;
END
$$;

SET LOCAL ROLE app_migrator;

CREATE FUNCTION public.release_job(
    p_job_id uuid,
    p_lease_token uuid)
  RETURNS boolean
  LANGUAGE plpgsql
  VOLATILE
  SECURITY DEFINER
  SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
  v_changed integer;
BEGIN
  IF pg_catalog.current_setting('app.scope', true) IS DISTINCT FROM 'account' THEN
    RETURN false;
  END IF;

  UPDATE public.job
     SET status = 'pending',
         lease_until = NULL,
         lease_token = NULL,
         attempts = GREATEST(attempts - 1, 0)
   WHERE id = p_job_id
     AND status = 'running'
     AND lease_token = p_lease_token;
  GET DIAGNOSTICS v_changed = ROW_COUNT;
  RETURN v_changed = 1;
END;
$$;

RESET ROLE;

-- A conta sobre attempts lê a coluna, e por isso o SELECT acompanha o UPDATE.
GRANT SELECT (attempts), UPDATE (attempts) ON public.job TO app_queue;

REVOKE ALL ON FUNCTION public.release_job(uuid, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.release_job(uuid, uuid) TO app_worker, app_seal;
-- Fora do app_migrator: ele não é membro do app_queue e não pode lhe passar a função. A troca vem
-- por último, para o REVOKE e o GRANT não dependerem da herança do novo dono.
ALTER FUNCTION public.release_job(uuid, uuid) OWNER TO app_queue;
