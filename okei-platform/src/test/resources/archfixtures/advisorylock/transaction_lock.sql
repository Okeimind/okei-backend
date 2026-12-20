-- Cumpre a regra: trava de transação que não espera.
SELECT pg_try_advisory_xact_lock(42);
