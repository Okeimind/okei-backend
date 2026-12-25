-- Keystore: os instantes da maintenance_run passam a vir do relógio do banco.
--
-- Quem aplica: o administrador do banco do keystore, como a V1.
--
-- Até a V8, a aplicação gravava pending_since (o pedido do ciclo de WAL) e succeeded_at (a última
-- conclusão) com o relógio dela. O gatilho maintenance_run_database_time agora grava os dois com
-- statement_timestamp() e recusa o instante trazido por quem grava, também pelo dono e pelo
-- administrador. Se o relógio do banco estava adiantado e foi corrigido, a conclusão seguinte
-- corrige o succeeded_at. O tempo decorrido também se calcula no banco, na consulta que lê a linha.
--
-- Quem grava diz o que aconteceu mudando uma contagem, uma por comando:
--   requests + 1     pede o ciclo: pending_since recebe agora, só se estiver nulo
--   completions + 1  conclui o ciclo pedido: succeeded_at recebe agora e pending_since fica nulo
--   beat             batimento do ciclo, não mexe nos instantes
--
-- O ks_maintainer perde o INSERT, que nenhum código usa desde que a V8 criou a linha wal_cycle, e o
-- UPDATE da tabela inteira. Fica com o SELECT e com o UPDATE das três contagens. As linhas que já
-- existem ficam com os instantes que têm.

SET LOCAL ROLE ks_migrator;

ALTER TABLE maintenance_run ADD COLUMN requests bigint NOT NULL DEFAULT 0;
ALTER TABLE maintenance_run ADD COLUMN completions bigint NOT NULL DEFAULT 0;

CREATE FUNCTION public.maintenance_run_database_time()
  RETURNS trigger
  LANGUAGE plpgsql
  SECURITY INVOKER
  SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
  IF TG_OP = 'INSERT' THEN
    IF NEW.succeeded_at IS NOT NULL OR NEW.pending_since IS NOT NULL THEN
      RAISE EXCEPTION USING ERRCODE = 'MR001',
        MESSAGE = 'the instants of a maintenance run come from the database clock';
    END IF;
    RETURN NEW;
  END IF;
  IF NEW.succeeded_at IS DISTINCT FROM OLD.succeeded_at
     OR NEW.pending_since IS DISTINCT FROM OLD.pending_since THEN
    RAISE EXCEPTION USING ERRCODE = 'MR001',
      MESSAGE = 'the instants of a maintenance run come from the database clock';
  END IF;
  IF NEW.requests = OLD.requests AND NEW.completions = OLD.completions THEN
    RETURN NEW;
  END IF;
  IF NEW.requests = OLD.requests + 1 AND NEW.completions = OLD.completions THEN
    NEW.pending_since := COALESCE(OLD.pending_since, pg_catalog.statement_timestamp());
    RETURN NEW;
  END IF;
  IF NEW.completions = OLD.completions + 1 AND NEW.requests = OLD.requests
     AND OLD.pending_since IS NOT NULL THEN
    NEW.succeeded_at := pg_catalog.statement_timestamp();
    NEW.pending_since := NULL;
    RETURN NEW;
  END IF;
  RAISE EXCEPTION USING ERRCODE = 'MR002',
    MESSAGE = 'a maintenance run records one request or one completion of a pending request';
END;
$$;

CREATE TRIGGER maintenance_run_database_time
  BEFORE INSERT OR UPDATE ON public.maintenance_run
  FOR EACH ROW EXECUTE FUNCTION public.maintenance_run_database_time();

REVOKE INSERT, UPDATE ON public.maintenance_run FROM ks_maintainer;
GRANT UPDATE (beat, requests, completions) ON public.maintenance_run TO ks_maintainer;

RESET ROLE;
