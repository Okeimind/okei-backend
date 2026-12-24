-- Isca: a criação simultânea noutro banco do cluster chega como unique_violation e escapa.
DO $$
BEGIN
  BEGIN
    CREATE ROLE bait_role;
  EXCEPTION WHEN duplicate_object THEN
    NULL;
  END;
END
$$;
