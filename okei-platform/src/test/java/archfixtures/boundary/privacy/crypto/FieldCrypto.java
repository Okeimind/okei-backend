package archfixtures.boundary.privacy.crypto;

/** Cifra de campo da isca, no subpacote público da privacy. */
public class FieldCrypto {
  public byte[] encrypt(String value) {
    return value.getBytes();
  }
}
