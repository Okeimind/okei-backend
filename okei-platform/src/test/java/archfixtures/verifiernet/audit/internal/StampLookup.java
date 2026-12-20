package archfixtures.verifiernet.audit.internal;

import archfixtures.verifiernet.shared.TimestampPort;

/** Segundo salto da isca: chega à porta do carimbo. */
public class StampLookup {

  private final TimestampPort port;

  public StampLookup(TimestampPort port) {
    this.port = port;
  }

  public byte[] stamp(byte[] digest) {
    return port.timestamp(digest);
  }
}
