-- Keystore: conferência dos direitos de WAL do ks_maintainer.
--
-- Quem aplica: o administrador do banco do keystore, como a V1. Não cria nem altera nada.
--
-- A V8 concede ao ks_maintainer EXECUTE em pg_switch_wal() e pg_ls_waldir() e o papel
-- pg_checkpoint. Quem não é dono de um objeto e tem algum privilégio nele, sem o direito de
-- repassar, recebe do GRANT um aviso, e não um erro: a V8 termina sem ter concedido. É o caso de um
-- administrador membro de pg_monitor, que executa pg_ls_waldir().
--
-- Sem os três direitos, o ciclo de WAL não roda e a chave destruída fica no pg_wal sem prazo em
-- tempo. A migração falha e nomeia o que falta; onde a V8 concedeu, ela passa. A V8 não roda de
-- novo: depois da falha, um superusuário concede o que falta direto ao ks_maintainer.

DO $$
DECLARE
  missing text[] := ARRAY[]::text[];
BEGIN
  IF NOT pg_catalog.has_function_privilege(
      'ks_maintainer', 'pg_catalog.pg_switch_wal()', 'EXECUTE') THEN
    missing := missing || 'EXECUTE on pg_switch_wal()'::text;
  END IF;
  IF NOT pg_catalog.has_function_privilege(
      'ks_maintainer', 'pg_catalog.pg_ls_waldir()', 'EXECUTE') THEN
    missing := missing || 'EXECUTE on pg_ls_waldir()'::text;
  END IF;
  IF NOT pg_catalog.pg_has_role('ks_maintainer', 'pg_checkpoint', 'USAGE') THEN
    missing := missing || 'membership in pg_checkpoint'::text;
  END IF;
  IF pg_catalog.cardinality(missing) > 0 THEN
    RAISE EXCEPTION 'role ks_maintainer lacks %; the WAL cycle of the keystore cannot run without it',
      pg_catalog.array_to_string(missing, ', ')
      USING HINT = 'have a superuser grant it to ks_maintainer, then apply the migrations again';
  END IF;
END
$$;
