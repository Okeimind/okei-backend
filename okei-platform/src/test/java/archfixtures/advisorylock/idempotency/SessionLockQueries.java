package archfixtures.advisorylock.idempotency;

/** Isca: trava consultiva de sessão, que fica presa na conexão devolvida ao pool. */
public class SessionLockQueries {

  static final String LOCK = "SELECT pg_advisory_lock(?)";
  static final String TRY_LOCK = "SELECT PG_TRY_ADVISORY_LOCK(?)";
  static final String UNLOCK = "SELECT pg_advisory_unlock_all()";
}
