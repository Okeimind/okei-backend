package archfixtures.jobhandler.privacy;

import archfixtures.jobhandler.ops.PhasedJobHandler;
import archfixtures.jobhandler.privacy.internal.AttemptRecord;

/** Controle que passa: três fases, com a gravação num bean transacional comum. */
public class PhasedHandler implements PhasedJobHandler {

  private final AttemptRecord attempts;

  public PhasedHandler(AttemptRecord attempts) {
    this.attempts = attempts;
  }

  @Override
  public String type() {
    return "compliant.phased";
  }

  @Override
  public void prepare() {
    attempts.save();
  }

  @Override
  public void call() {}

  @Override
  public void apply() {
    attempts.save();
  }
}
