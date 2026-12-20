package archfixtures.verifiernet.audit.internal;

import archfixtures.verifiernet.shared.WormPort;

/** Segundo salto da isca: chega à porta da WORM. */
public class WormLookup {

  private final WormPort port;

  public WormLookup(WormPort port) {
    this.port = port;
  }

  public byte[] read(String key) {
    return port.read(key, "v1");
  }
}
