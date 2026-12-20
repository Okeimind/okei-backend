package archfixtures.cryptoboundary.privacy.internal.keys;

/** Repositório do keystore da isca. */
public class SignerKeyRepository {
  public byte[] wrappedKey(String keyRef) {
    return new byte[60];
  }
}
