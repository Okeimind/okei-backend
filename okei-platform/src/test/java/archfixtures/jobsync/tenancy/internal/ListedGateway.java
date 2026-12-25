package archfixtures.jobsync.tenancy.internal;

import archfixtures.jobsync.sealing.internal.AfterCommitRecorder;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Registra uma sincronização e chama outra classe que registra a dela. */
public class ListedGateway {

  private final AfterCommitRecorder recorder;

  public ListedGateway(AfterCommitRecorder recorder) {
    this.recorder = recorder;
  }

  public void open() {
    TransactionSynchronizationManager.registerSynchronization(null);
    recorder.record(null);
  }
}
