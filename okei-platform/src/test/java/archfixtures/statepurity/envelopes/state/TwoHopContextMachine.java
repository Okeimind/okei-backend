package archfixtures.statepurity.envelopes.state;

import archfixtures.statepurity.envelopes.internal.ContextBridge;

public class TwoHopContextMachine {

  public void apply(ContextBridge bridge) {
    bridge.run(() -> {});
  }
}
