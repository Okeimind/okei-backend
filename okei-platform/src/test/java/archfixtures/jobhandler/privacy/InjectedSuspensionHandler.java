package archfixtures.jobhandler.privacy;

import archfixtures.jobhandler.ops.PhasedJobHandler;

/** Isca por interface injetada, no modo de três fases: o tratador só conhece a interface. */
public class InjectedSuspensionHandler implements PhasedJobHandler {

  private final KeyRemoval removal;

  public InjectedSuspensionHandler(KeyRemoval removal) {
    this.removal = removal;
  }

  @Override
  public String type() {
    return "bait.injected";
  }

  @Override
  public void prepare() {}

  @Override
  public void call() {
    removal.remove();
  }

  @Override
  public void apply() {}
}
