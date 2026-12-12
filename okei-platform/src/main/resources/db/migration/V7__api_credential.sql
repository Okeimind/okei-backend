-- Credenciais de API do módulo iam e a função de bootstrap que localiza a credencial.
--
-- api_credential é tabela de tenant com a política padrão (docs/dev/tenant-isolation.md).
-- account_id nulo marca a credencial da organização. A chave composta para account não confere a
-- linha com conta nula (MATCH SIMPLE), e por isso organization_id também referencia organization.
--
-- O segredo da chave nunca chega ao banco. secret_sha256 guarda o SHA-256 do segredo, 32 bytes.
-- key_id é público: localiza a credencial e não serve para autenticar.
--
-- Escrita: nenhum papel de runtime grava na tabela nesta migração. A criação, a rotação, a
-- revogação e o último uso chegam com as rotas de credencial e com a ferramenta de operação, cada
-- uma com o grant por coluna dela. app_api lê por coluna, sem secret_sha256; só a função de
-- bootstrap lê o hash.
--
-- created_at, expires_at, revoked_at e last_used_at vêm do Clock da aplicação, sem DEFAULT do
-- relógio do banco.

SET LOCAL ROLE app_migrator;

CREATE TABLE public.api_credential (
  id              uuid        PRIMARY KEY,
  organization_id uuid        NOT NULL REFERENCES public.organization (id),
  account_id      uuid,
  environment     text        NOT NULL CHECK (environment IN ('production', 'sandbox')),
  name            text        NOT NULL CHECK (char_length(name) BETWEEN 1 AND 200),
  key_id          text        NOT NULL CHECK (key_id ~ '^[0-9a-f]{32}$'),
  secret_sha256   bytea       NOT NULL CHECK (octet_length(secret_sha256) = 32),
  scopes          text[]      NOT NULL
                              CHECK (cardinality(scopes) BETWEEN 1 AND 32
                                     AND array_ndims(scopes) = 1
                                     AND array_position(scopes, NULL) IS NULL),
  expires_at      timestamptz,
  revoked_at      timestamptz,
  last_used_at    timestamptz,
  created_at      timestamptz NOT NULL,
  CONSTRAINT api_credential_key_id_key UNIQUE (key_id),
  CONSTRAINT api_credential_account_fkey FOREIGN KEY (account_id, organization_id, environment)
    REFERENCES public.account (id, organization_id, environment),
  -- accounts:manage é escopo só de credencial de organização.
  CONSTRAINT api_credential_account_scope_check
    CHECK (account_id IS NULL OR NOT ('accounts:manage' = ANY (scopes)))
);

CREATE INDEX api_credential_tenant_idx ON public.api_credential (organization_id, account_id);

ALTER TABLE public.api_credential ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.api_credential FORCE ROW LEVEL SECURITY;

CREATE POLICY tenant_isolation ON public.api_credential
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

-- Leitura por coluna, sem o hash. Nenhum outro privilégio de runtime.
GRANT SELECT (id, organization_id, account_id, environment, name, key_id, scopes, expires_at,
              revoked_at, last_used_at, created_at)
  ON public.api_credential TO app_api;

-- Localiza a credencial pelo key_id, sem contexto de tenant. Devolve só o que a autenticação usa:
-- a identificação do tenant, o hash, os escopos, a expiração, o estado da conta (nulo para
-- credencial de organização) e o estado da organização. Credencial revogada não devolve linha,
-- como key_id desconhecido. A expiração não é filtrada aqui: a aplicação a confere com o Clock.
-- SECURITY DEFINER com dono app_bootstrap (BYPASSRLS); search_path fixo e nomes qualificados.
CREATE FUNCTION public.resolve_credential(p_key_id text)
  RETURNS TABLE (
    id uuid,
    organization_id uuid,
    account_id uuid,
    environment text,
    secret_sha256 bytea,
    scopes text[],
    expires_at timestamptz,
    account_status text,
    organization_status text)
  LANGUAGE sql
  STABLE
  SECURITY DEFINER
  SET search_path = pg_catalog, pg_temp
AS $$
  SELECT c.id, c.organization_id, c.account_id, c.environment, c.secret_sha256, c.scopes,
         c.expires_at, a.status, o.status
    FROM public.api_credential c
    JOIN public.organization o ON o.id = c.organization_id
    LEFT JOIN public.account a ON a.id = c.account_id
   WHERE c.key_id = p_key_id
     AND c.revoked_at IS NULL
$$;

RESET ROLE;

-- Fora do app_migrator: ele não é membro do app_bootstrap e não pode lhe passar a função. O
-- app_bootstrap lê só as colunas que o corpo usa.
GRANT SELECT (id, organization_id, account_id, environment, key_id, secret_sha256, scopes,
              expires_at, revoked_at)
  ON public.api_credential TO app_bootstrap;
GRANT SELECT (id, status) ON public.account TO app_bootstrap;
GRANT SELECT (id, status) ON public.organization TO app_bootstrap;

ALTER FUNCTION public.resolve_credential(text) OWNER TO app_bootstrap;
REVOKE ALL ON FUNCTION public.resolve_credential(text) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.resolve_credential(text) TO app_api;
