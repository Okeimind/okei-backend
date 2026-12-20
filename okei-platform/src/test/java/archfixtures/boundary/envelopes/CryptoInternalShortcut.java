package archfixtures.boundary.envelopes;

import archfixtures.boundary.privacy.crypto.internal.CipherCore;

/** Isca: usa um pacote abaixo do subpacote público da privacy. */
public class CryptoInternalShortcut {
  public byte[] seal(byte[] value) {
    return new CipherCore().seal(value);
  }
}
