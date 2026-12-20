package archfixtures.boundary.envelopes;

import archfixtures.boundary.privacy.crypto.FieldCrypto;

/** Conforme: usa a cifra de campo do subpacote público da privacy. */
public class SignerFieldCipher {
  public byte[] seal(FieldCrypto crypto, String phone) {
    return crypto.encrypt(phone);
  }
}
