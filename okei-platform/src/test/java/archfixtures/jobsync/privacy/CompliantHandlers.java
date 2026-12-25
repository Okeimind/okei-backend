package archfixtures.jobsync.privacy;

import archfixtures.jobsync.ops.PhasedJobHandler;
import archfixtures.jobsync.tenancy.TenantContext;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Controles que passam. */
public final class CompliantHandlers {

  private CompliantHandlers() {}

  /** Alcança quem registra só pelo contexto de tenant, que está na lista fixa. */
  public static class UsesTheTenantContext implements PhasedJobHandler {
    private final TenantContext tenants;

    public UsesTheTenantContext(TenantContext tenants) {
      this.tenants = tenants;
    }

    @Override
    public void apply() {
      tenants.run(() -> {});
    }
  }

  /** Só pergunta se há transação, como a trilha e a destruição de chave. */
  public static class AsksForTheTransaction implements PhasedJobHandler {
    @Override
    public void call() {
      if (TransactionSynchronizationManager.isActualTransactionActive()) {
        throw new IllegalStateException();
      }
    }
  }
}
