package archfixtures.jobhandler.sealing.internal;

/** Primeiro salto: não suspende nada, só repassa. */
public class SealSteps {

  private final SuspendedCaller caller;

  public SealSteps(SuspendedCaller caller) {
    this.caller = caller;
  }

  public void run() {
    caller.call();
  }
}
