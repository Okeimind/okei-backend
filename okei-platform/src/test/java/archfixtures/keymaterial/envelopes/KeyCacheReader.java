package archfixtures.keymaterial.envelopes;

import archfixtures.keymaterial.privacy.internal.keys.KeyCache;

/** Isca: lê o cache interno de chaves da privacy. */
public class KeyCacheReader {
  public byte[] read(String keyRef) {
    return new KeyCache().get(keyRef);
  }
}
