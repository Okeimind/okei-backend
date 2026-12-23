package archfixtures.validatordeps.shared;

import archfixtures.validatordeps.audit.anchor.CheckpointRunner;

/** Classe de shared que usa o job da âncora. */
public class AnchorStatus {
  private final CheckpointRunner runner = new CheckpointRunner();

  public long lastId() {
    return runner.lastId();
  }
}
