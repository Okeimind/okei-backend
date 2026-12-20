package archfixtures.advisorylock.idempotency;

/** Isca: trava de transação que espera a outra requisição terminar. */
public class WaitingLockQueries {

  static final String WAIT = "SELECT pg_advisory_xact_lock(?)";
  static final String SHARED = "SELECT pg_try_advisory_xact_lock_shared(?)";
}
