-- Keystore: chave apagada só pela destruição.
--
-- Quem aplica: o administrador da instância do keystore, como a V1.
--
-- O ks_app perde o DELETE direto na signer_key. A linha sai só pela função destroy_signer_key,
-- que grava a lápide no tombstone_log e apaga a chave no mesmo comando, na transação de quem
-- chama. Sem a lápide, nenhuma chave sai pelo papel de runtime.

SET LOCAL ROLE ks_migrator;

REVOKE DELETE ON signer_key FROM ks_app;

-- Passo 3 da destruição: lápide no tombstone_log (a primeira fica) e a chave fora, juntos.
-- Devolve true quando a linha da chave existia e saiu agora.
CREATE FUNCTION destroy_signer_key(p_key_ref uuid, p_destroyed_at timestamptz, p_reason text)
  RETURNS boolean
  LANGUAGE plpgsql
  SECURITY DEFINER
  SET search_path = pg_catalog, pg_temp
AS $fn$
DECLARE
  removed integer;
BEGIN
  IF p_key_ref IS NULL OR p_destroyed_at IS NULL
      OR p_reason IS NULL OR p_reason NOT IN ('retention', 'data_subject', 'controller') THEN
    RAISE EXCEPTION 'invalid tombstone' USING ERRCODE = '22023';
  END IF;
  INSERT INTO public.tombstone_log (key_ref, destroyed_at, reason)
    VALUES (p_key_ref, p_destroyed_at, p_reason)
    ON CONFLICT (key_ref) DO NOTHING;
  DELETE FROM public.signer_key WHERE key_ref = p_key_ref;
  GET DIAGNOSTICS removed = ROW_COUNT;
  RETURN removed > 0;
END
$fn$;

REVOKE ALL ON FUNCTION destroy_signer_key(uuid, timestamptz, text) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION destroy_signer_key(uuid, timestamptz, text) TO ks_app;

RESET ROLE;
