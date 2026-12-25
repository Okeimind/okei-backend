package archfixtures.jobsync.sealing.internal;

import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Segundo salto: registra a sincronização. */
public class AfterCommitRecorder {

  public void record(TransactionSynchronization synchronization) {
    TransactionSynchronizationManager.registerSynchronization(synchronization);
  }
}
