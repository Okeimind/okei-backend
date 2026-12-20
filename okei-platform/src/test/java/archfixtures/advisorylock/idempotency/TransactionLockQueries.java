package archfixtures.advisorylock.idempotency;

/** Cumpre a regra: trava de transação que não espera. */
public class TransactionLockQueries {

  static final String TRY = "SELECT pg_try_advisory_xact_lock(?)";
}
