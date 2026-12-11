package archfixtures.boundary.envelopes;

import archfixtures.boundary.audit.AnchorPort;

public class AnchorClient {

  private final AnchorPort anchor;

  public AnchorClient(AnchorPort anchor) {
    this.anchor = anchor;
  }
}
