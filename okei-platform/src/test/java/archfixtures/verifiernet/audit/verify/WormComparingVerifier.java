package archfixtures.verifiernet.audit.verify;

import archfixtures.verifiernet.audit.internal.WormLookup;

/** Isca: chega à WORM em dois saltos. */
public class WormComparingVerifier {

  private final WormLookup lookup;

  public WormComparingVerifier(WormLookup lookup) {
    this.lookup = lookup;
  }

  public byte[] compare(String key) {
    return lookup.read(key);
  }
}
