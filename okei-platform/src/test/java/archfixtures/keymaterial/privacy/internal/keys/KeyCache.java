package archfixtures.keymaterial.privacy.internal.keys;

/** Cache de chaves da isca, interno da privacy. */
public class KeyCache {
  public byte[] get(String keyRef) {
    return new byte[32];
  }
}
