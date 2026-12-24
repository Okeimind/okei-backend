-- Isca: MEMBER é verdadeiro para o membro sem herança, que não tem o privilégio do papel.
DO $$
BEGIN
  IF NOT pg_catalog.pg_has_role(current_user, 'bait_owner', 'MEMBER') THEN
    RAISE EXCEPTION 'not a member';
  END IF;
END
$$;
