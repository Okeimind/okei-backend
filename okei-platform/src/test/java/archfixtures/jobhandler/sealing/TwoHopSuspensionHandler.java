package archfixtures.jobhandler.sealing;

import archfixtures.jobhandler.ops.JobHandler;
import archfixtures.jobhandler.sealing.internal.SealSteps;

/** Isca em dois saltos: o tratador chama um serviço, e o serviço chama quem suspende. */
public class TwoHopSuspensionHandler implements JobHandler {

  private final SealSteps steps;

  public TwoHopSuspensionHandler(SealSteps steps) {
    this.steps = steps;
  }

  @Override
  public String type() {
    return "bait.two-hops";
  }

  @Override
  public void handle() {
    steps.run();
  }
}
