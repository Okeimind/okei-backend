package archfixtures.validatordeps.shared;

import archfixtures.validatordeps.privacy.crypto.FieldCrypto;

/** Classe de shared que decifra um campo do signatário: o segundo salto da isca. */
public class FieldReader {
  private final FieldCrypto crypto = new FieldCrypto();

  public String read(String keyRef, byte[] ciphertext) {
    return crypto.decrypt(keyRef, ciphertext);
  }
}
