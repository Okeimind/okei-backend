package archfixtures.jobsync.tenancy;

/** Imita a abertura do contexto de tenant. */
public interface TenantContext {

  void run(Runnable work);
}
