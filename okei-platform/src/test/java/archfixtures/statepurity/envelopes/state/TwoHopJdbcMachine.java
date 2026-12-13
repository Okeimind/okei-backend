package archfixtures.statepurity.envelopes.state;

import archfixtures.statepurity.envelopes.internal.ConnectionBridge;

public class TwoHopJdbcMachine {

  private final ConnectionBridge bridge = new ConnectionBridge();

  public ConnectionBridge bridge() {
    return bridge;
  }
}
