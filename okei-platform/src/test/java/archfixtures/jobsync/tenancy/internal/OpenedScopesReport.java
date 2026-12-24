package archfixtures.jobsync.tenancy.internal;

import org.springframework.transaction.support.TransactionSynchronizationManager;

/** O nome começa como o de uma entrada da lista fixa, e a classe não está nela. */
public class OpenedScopesReport {

  public void write() {
    TransactionSynchronizationManager.registerSynchronization(null);
  }
}
