package archfixtures.keymaterial.envelopes;

import archfixtures.keymaterial.privacy.KeyService;
import archfixtures.keymaterial.privacy.crypto.FieldCrypto;

/** Isca: monta a própria cifra de campo em vez de receber o bean da privacy. */
public class OwnFieldCrypto {
  public FieldCrypto build(KeyService keys) {
    return new FieldCrypto(keys);
  }
}
