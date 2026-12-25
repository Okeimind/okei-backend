-- Última conclusão dos controles periódicos sem outro estado no banco: a conferência diária da
-- âncora, por ambiente, e o verificador de destruição de chave, que não é por ambiente (all). O
-- worker lê a linha na subida para publicar a idade do controle e agendar a primeira rodada pelo
-- tempo que falta. Descrita em docs/dev/anchor.md.
--
-- Sem tenant e sem RLS: a linha guarda só o controle, o ambiente, o instante e a contagem.
--
-- O instante é sempre do relógio do banco. O gatilho control_run_database_time grava
-- statement_timestamp() e recusa o instante trazido por quem grava, também pelo dono e pelo
-- administrador: ninguém registra uma conclusão no futuro para esconder um controle parado. Se o
-- relógio do banco estava adiantado e foi corrigido, a conclusão seguinte corrige o instante. O
-- tempo decorrido também se calcula no banco, na consulta que lê a linha.
--
-- Uma conclusão se grava assim, sem informar o instante:
--   INSERT INTO control_run (control, environment) VALUES (...)
--   ON CONFLICT (control, environment) DO UPDATE SET conclusions = control_run.conclusions + 1
--
-- Só o app_worker lê e grava, e nas colunas que o comando acima usa. Ninguém apaga nem esvazia a
-- tabela: o gatilho control_run_no_removal recusa DELETE e TRUNCATE para todo papel. Quem tem a
-- credencial do dono desliga os gatilhos.

SET LOCAL ROLE app_migrator;

CREATE TABLE public.control_run (
  control      text        NOT NULL
                           CONSTRAINT control_run_control_check
                           CHECK (control IN ('anchor_conference', 'destruction_verifier')),
  environment  text        NOT NULL
                           CONSTRAINT control_run_environment_check
                           CHECK (environment IN ('production', 'sandbox', 'all')),
  concluded_at timestamptz NOT NULL,
  conclusions  bigint      NOT NULL DEFAULT 1,
  CONSTRAINT control_run_pkey PRIMARY KEY (control, environment),
  -- O verificador só com all; a conferência só com um dos dois ambientes.
  CONSTRAINT control_run_scope_check
    CHECK ((control = 'destruction_verifier') = (environment = 'all'))
);

CREATE FUNCTION public.control_run_database_time()
  RETURNS trigger
  LANGUAGE plpgsql
  SECURITY INVOKER
  SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
  IF TG_OP = 'INSERT' THEN
    IF NEW.concluded_at IS NOT NULL THEN
      RAISE EXCEPTION USING ERRCODE = 'CR001',
        MESSAGE = 'the instant of a control run comes from the database clock';
    END IF;
    IF NEW.conclusions IS DISTINCT FROM 1 THEN
      RAISE EXCEPTION USING ERRCODE = 'CR002',
        MESSAGE = 'a control run counts one conclusion at a time';
    END IF;
    NEW.concluded_at := pg_catalog.statement_timestamp();
    RETURN NEW;
  END IF;
  IF NEW.concluded_at IS DISTINCT FROM OLD.concluded_at THEN
    RAISE EXCEPTION USING ERRCODE = 'CR001',
      MESSAGE = 'the instant of a control run comes from the database clock';
  END IF;
  IF NEW.control IS DISTINCT FROM OLD.control
     OR NEW.environment IS DISTINCT FROM OLD.environment
     OR NEW.conclusions IS DISTINCT FROM OLD.conclusions + 1 THEN
    RAISE EXCEPTION USING ERRCODE = 'CR002',
      MESSAGE = 'a control run counts one conclusion at a time';
  END IF;
  NEW.concluded_at := pg_catalog.statement_timestamp();
  RETURN NEW;
END;
$$;

CREATE TRIGGER control_run_database_time
  BEFORE INSERT OR UPDATE ON public.control_run
  FOR EACH ROW EXECUTE FUNCTION public.control_run_database_time();

CREATE FUNCTION public.control_run_no_removal()
  RETURNS trigger
  LANGUAGE plpgsql
  SECURITY INVOKER
  SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
  RAISE EXCEPTION USING ERRCODE = 'CR003', MESSAGE = 'control runs are never removed';
END;
$$;

CREATE TRIGGER control_run_no_removal
  BEFORE DELETE OR TRUNCATE ON public.control_run
  FOR EACH STATEMENT EXECUTE FUNCTION public.control_run_no_removal();

GRANT SELECT, INSERT (control, environment), UPDATE (conclusions)
  ON public.control_run TO app_worker;

RESET ROLE;
