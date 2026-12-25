package archfixtures.jobsync.tenancy.internal;

import archfixtures.jobsync.tenancy.TenantContext;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Imita quem marca a transação: registra uma sincronização e está na lista fixa do teste. */
public class OpenedScopes implements TenantContext {

  @Override
  public void run(Runnable work) {
    TransactionSynchronizationManager.registerSynchronization(new Marker());
    work.run();
  }

  private static final class Marker implements TransactionSynchronization {}
}
