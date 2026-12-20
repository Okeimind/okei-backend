package archfixtures.keymaterial.privacy.crypto;

import archfixtures.keymaterial.privacy.KeyService;

/** Cifra de campo da isca: montada só pela privacy. */
public class FieldCrypto {
  private final KeyService keys;

  public FieldCrypto(KeyService keys) {
    this.keys = keys;
  }

  public byte[] encrypt(String value) {
    return keys.toString().getBytes();
  }
}
