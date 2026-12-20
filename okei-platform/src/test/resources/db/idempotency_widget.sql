-- Tabelas só de teste dos testes de idempotência. Seguem o padrão de tabela de tenant de
-- docs/dev/tenant-isolation.md, num schema de teste que nunca entra em db/migration.
--
-- widget: o recurso que o endpoint de teste cria e cancela.
-- commit_bomb: linha com chave estrangeira adiada para um widget que não existe; a transação que a
-- grava falha na hora do commit.

CREATE SCHEMA idem_test AUTHORIZATION app_migrator;
GRANT USAGE ON SCHEMA idem_test TO app_api;

SET ROLE app_migrator;

CREATE TABLE idem_test.widget (
  id              uuid        PRIMARY KEY,
  organization_id uuid        NOT NULL,
  account_id      uuid        NOT NULL,
  environment     text        NOT NULL,
  label           text        NOT NULL,
  canceled        boolean     NOT NULL,
  created_at      timestamptz NOT NULL
);

CREATE TABLE idem_test.commit_bomb (
  id              uuid PRIMARY KEY,
  organization_id uuid NOT NULL,
  account_id      uuid NOT NULL,
  environment     text NOT NULL,
  widget_id       uuid NOT NULL REFERENCES idem_test.widget (id) DEFERRABLE INITIALLY DEFERRED
);

DO $$
DECLARE
  v_table text;
  v_expression constant text :=
    $e$NULLIF(current_setting('app.xact_id', true), '') = pg_current_xact_id_if_assigned()::text
    AND environment = NULLIF(current_setting('app.env', true), '')
    AND organization_id = NULLIF(current_setting('app.org_id', true), '')::uuid
    AND CASE NULLIF(current_setting('app.scope', true), '')
          WHEN 'org'     THEN true
          WHEN 'account' THEN account_id = NULLIF(current_setting('app.account_id', true), '')::uuid
          ELSE false
        END$e$;
BEGIN
  FOREACH v_table IN ARRAY ARRAY['widget', 'commit_bomb']
  LOOP
    EXECUTE format('ALTER TABLE idem_test.%I ENABLE ROW LEVEL SECURITY', v_table);
    EXECUTE format('ALTER TABLE idem_test.%I FORCE ROW LEVEL SECURITY', v_table);
    EXECUTE format('CREATE POLICY tenant_isolation ON idem_test.%I USING (%s) WITH CHECK (%s)',
                   v_table, v_expression, v_expression);
  END LOOP;
END
$$;

GRANT SELECT, INSERT, UPDATE (canceled) ON idem_test.widget TO app_api;
GRANT SELECT, INSERT ON idem_test.commit_bomb TO app_api;

RESET ROLE;
