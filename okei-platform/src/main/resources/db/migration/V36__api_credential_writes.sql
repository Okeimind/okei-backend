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

SET LOCAL ROLE app_migrator;

-- CREATE TRIGGER espera as gravações em curso na tabela, e as novas esperam atrás dele; a leitura
-- da autenticação não espera. Se a trava não vier em 5 segundos, a migração falha e pode ser
-- repetida.
SET LOCAL lock_timeout = '5s';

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

REVOKE ALL ON public.api_credential FROM app_api;
GRANT SELECT (id, organization_id, account_id, environment, name, key_id, scopes, expires_at,
              revoked_at, last_used_at, created_at)
  ON public.api_credential TO app_api;
GRANT INSERT (id, organization_id, account_id, environment, name, key_id, secret_sha256, scopes,
              expires_at, created_at)
  ON public.api_credential TO app_api;
GRANT UPDATE (revoked_at, last_used_at) ON public.api_credential TO app_api;

RESET ROLE;
