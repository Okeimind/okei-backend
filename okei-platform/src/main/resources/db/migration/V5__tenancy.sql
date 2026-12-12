-- Organizações e contas do módulo tenancy, e a chave estrangeira de job para account.
--
-- organization e account são tabelas de tenant com variantes da política padrão
-- (docs/dev/tenant-isolation.md):
--   account: a coluna que identifica a conta é o id. O escopo account vê só a própria conta;
--     o escopo org vê as contas da organização no ambiente do contexto.
--   organization: não tem ambiente, porque a organização tem contas dos dois ambientes. Só o
--     escopo org vê a linha, e só a da própria organização. O escopo account não vê nenhuma
--     linha nem coluna. A política exige app.env válido para que um contexto incompleto não
--     enxergue nada, como nas outras tabelas.
--
-- Os papéis de runtime só leem as duas tabelas. A escrita chega com as rotas de conta e com a
-- ferramenta de operação, cada uma com o grant por coluna dela.
--
-- created_at vem do Clock da aplicação, sem DEFAULT do relógio do banco. As retenções não têm
-- valor padrão: o valor vem da configuração da conta na criação.
--
-- Trio coerente: account tem UNIQUE (id, organization_id, environment), e toda tabela de
-- tenant com account_id referencia esse trio. Um job com o organization_id de uma organização
-- e a conta de outra não grava, mesmo com um contexto montado errado. A checagem da chave
-- ignora a RLS e não pede privilégio em account; o erro é o mesmo para conta de outra
-- organização e para conta inexistente.

SET LOCAL ROLE app_migrator;

CREATE TABLE public.organization (
  id         uuid        PRIMARY KEY,
  name       text        NOT NULL CHECK (char_length(name) BETWEEN 1 AND 200),
  status     text        NOT NULL DEFAULT 'active' CHECK (status IN ('active', 'deactivated')),
  created_at timestamptz NOT NULL
);

CREATE TABLE public.account (
  id                                 uuid        PRIMARY KEY,
  organization_id                    uuid        NOT NULL
                                                 REFERENCES public.organization (id),
  environment                        text        NOT NULL
                                                 CHECK (environment IN ('production', 'sandbox')),
  name                               text        NOT NULL CHECK (char_length(name) BETWEEN 1 AND 200),
  status                             text        NOT NULL DEFAULT 'active'
                                                 CHECK (status IN ('active', 'deactivated')),
  document_retention_years           integer     NOT NULL CHECK (document_retention_years > 0),
  image_retention_days               integer     NOT NULL CHECK (image_retention_days > 0),
  requires_unique_external_reference boolean     NOT NULL DEFAULT false,
  requires_geolocation               boolean     NOT NULL DEFAULT false,
  otp_moment                         text        NOT NULL DEFAULT 'before_content'
                                                 CHECK (otp_moment IN ('before_content', 'before_signing')),
  created_at                         timestamptz NOT NULL,
  CONSTRAINT account_tenant_key UNIQUE (id, organization_id, environment)
);

CREATE INDEX account_tenant_idx ON public.account (organization_id, id);

ALTER TABLE public.organization ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.organization FORCE ROW LEVEL SECURITY;

CREATE POLICY tenant_isolation ON public.organization
  USING (
    NULLIF(current_setting('app.xact_id', true), '') = pg_current_xact_id_if_assigned()::text
    AND NULLIF(current_setting('app.env', true), '') IN ('production', 'sandbox')
    AND id = NULLIF(current_setting('app.org_id', true), '')::uuid
    AND NULLIF(current_setting('app.scope', true), '') = 'org')
  WITH CHECK (
    NULLIF(current_setting('app.xact_id', true), '') = pg_current_xact_id_if_assigned()::text
    AND NULLIF(current_setting('app.env', true), '') IN ('production', 'sandbox')
    AND id = NULLIF(current_setting('app.org_id', true), '')::uuid
    AND NULLIF(current_setting('app.scope', true), '') = 'org');

ALTER TABLE public.account ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.account FORCE ROW LEVEL SECURITY;

CREATE POLICY tenant_isolation ON public.account
  USING (
    NULLIF(current_setting('app.xact_id', true), '') = pg_current_xact_id_if_assigned()::text
    AND environment = NULLIF(current_setting('app.env', true), '')
    AND organization_id = NULLIF(current_setting('app.org_id', true), '')::uuid
    AND CASE NULLIF(current_setting('app.scope', true), '')
          WHEN 'org'     THEN true
          WHEN 'account' THEN id = NULLIF(current_setting('app.account_id', true), '')::uuid
          ELSE false
        END)
  WITH CHECK (
    NULLIF(current_setting('app.xact_id', true), '') = pg_current_xact_id_if_assigned()::text
    AND environment = NULLIF(current_setting('app.env', true), '')
    AND organization_id = NULLIF(current_setting('app.org_id', true), '')::uuid
    AND CASE NULLIF(current_setting('app.scope', true), '')
          WHEN 'org'     THEN true
          WHEN 'account' THEN id = NULLIF(current_setting('app.account_id', true), '')::uuid
          ELSE false
        END);

GRANT SELECT ON public.organization TO app_api, app_worker, app_seal;
GRANT SELECT ON public.account TO app_api, app_worker, app_seal;

ALTER TABLE public.job
  ADD CONSTRAINT job_account_fkey FOREIGN KEY (account_id, organization_id, environment)
  REFERENCES public.account (id, organization_id, environment);

RESET ROLE;
