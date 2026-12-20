package archfixtures.keymaterial.envelopes;

import archfixtures.keymaterial.privacy.KeyService;
import archfixtures.keymaterial.privacy.crypto.ImageCrypto;

/** Isca: monta a própria cifra de imagem. */
public class OwnImageCrypto {
  public ImageCrypto build(KeyService keys) {
    return new ImageCrypto(keys);
  }
}
