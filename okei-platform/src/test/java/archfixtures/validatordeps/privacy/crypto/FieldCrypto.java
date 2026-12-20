package archfixtures.validatordeps.privacy.crypto;

/** Imita a cifra de campo do signatário. */
public class FieldCrypto {

  public String decrypt(String keyRef, byte[] ciphertext) {
    return keyRef + ciphertext.length;
  }
}
