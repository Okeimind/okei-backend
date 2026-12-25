-- Escrita de api_credential pelo app_api: as rotas de credencial criam, rotacionam e revogam, e o
-- acumulador do último uso avança last_used_at (docs/dev/credenciais-de-api.md).
--
-- O app_api insere por coluna, sem revoked_at nem last_used_at: a credencial nasce sem revogação e
-- sem uso. Só muda essas duas colunas. key_id, secret_sha256, scopes, expires_at, name, created_at e
-- as colunas de tenant não têm UPDATE, e a tabela não tem DELETE: trocar segredo, escopo ou prazo é
-- criar outra credencial. A leitura continua por coluna, sem o hash. O INSERT do app_ops não muda.
--
-- O REVOKE da tabela vem antes e tira também os privilégios de coluna, por isso o SELECT é
-- concedido de novo. Tudo roda na transação da migração.
--
-- O gatilho impõe o que o grant de coluna não impõe: revogação gravada não volta a nulo nem muda de
-- instante, por nenhum papel. Ele é SECURITY INVOKER, com search_path fixo e mensagem fixa, sem dado
-- da linha (SQLSTATE CD001). Dispara em todo UPDATE da linha, sem lista de colunas.
--
-- created_by guarda o id da credencial que criou ou rotacionou esta, e fica nulo na emitida pelo
-- operador. A chave composta prende quem criou à mesma organização e ao mesmo ambiente. A
-- conferência dela roda como dono, sem RLS: a credencial de organização que age numa conta grava o
-- próprio id. Apagar quem criou leva a coluna a nulo, e só ela, porque a lista de colunas deixa
-- organization_id e environment como estão. O app_api grava a coluna no INSERT e não a muda.

SET LOCAL ROLE app_migrator;

-- O ALTER TABLE espera as leituras em curso, e enquanto isso toda autenticação nova espera atrás
-- dele. Se a trava não vier em 2 segundos, a migração falha e pode ser repetida.
SET LOCAL lock_timeout = '2s';

CREATE FUNCTION public.api_credential_revocation_guard()
  RETURNS trigger
  LANGUAGE plpgsql
  SECURITY INVOKER
  SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
  IF OLD.revoked_at IS NOT NULL AND NEW.revoked_at IS DISTINCT FROM OLD.revoked_at THEN
    RAISE EXCEPTION USING ERRCODE = 'CD001', MESSAGE = 'api_credential revocation is final';
  END IF;
  RETURN NEW;
END;
$$;

CREATE TRIGGER api_credential_revocation_guard BEFORE UPDATE ON public.api_credential
  FOR EACH ROW EXECUTE FUNCTION public.api_credential_revocation_guard();

ALTER TABLE public.api_credential
  ADD COLUMN created_by uuid,
  ADD CONSTRAINT api_credential_tenant_key UNIQUE (id, organization_id, environment),
  ADD CONSTRAINT api_credential_created_by_fkey
    FOREIGN KEY (created_by, organization_id, environment)
    REFERENCES public.api_credential (id, organization_id, environment)
    ON DELETE SET NULL (created_by);

CREATE INDEX api_credential_created_by_idx ON public.api_credential (created_by)
  WHERE created_by IS NOT NULL;

REVOKE ALL ON public.api_credential FROM app_api;
GRANT SELECT (id, organization_id, account_id, environment, name, key_id, scopes, expires_at,
              revoked_at, last_used_at, created_at, created_by)
  ON public.api_credential TO app_api;
GRANT INSERT (id, organization_id, account_id, environment, name, key_id, secret_sha256, scopes,
              expires_at, created_at, created_by)
  ON public.api_credential TO app_api;
GRANT UPDATE (revoked_at, last_used_at) ON public.api_credential TO app_api;

RESET ROLE;
