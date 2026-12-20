package archfixtures.verifiernet.audit.verify;

import archfixtures.verifiernet.audit.internal.StampLookup;

/** Isca: chega ao carimbo em dois saltos. */
public class StampCheckingVerifier {

  private final StampLookup lookup;

  public StampCheckingVerifier(StampLookup lookup) {
    this.lookup = lookup;
  }

  public byte[] check(byte[] digest) {
    return lookup.stamp(digest);
  }
}
