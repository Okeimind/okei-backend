package archfixtures.jobsync.sealing.internal;

import archfixtures.jobsync.sealing.Recorder;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Implementação que o tratador não conhece: só a interface injetada leva até ela. */
public class InjectedRecorder implements Recorder {

  @Override
  public void record() {
    TransactionSynchronizationManager.registerSynchronization(null);
  }
}
