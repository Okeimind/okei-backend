package archfixtures.jobsync.sealing.internal;

/** Primeiro salto: não registra nada, só repassa. */
public class RecordingSteps {

  private final AfterCommitRecorder recorder;

  public RecordingSteps(AfterCommitRecorder recorder) {
    this.recorder = recorder;
  }

  public void run() {
    recorder.record(null);
  }
}
