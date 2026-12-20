package archfixtures.keymaterial.privacy;

import archfixtures.keymaterial.privacy.crypto.FieldCrypto;
import archfixtures.keymaterial.privacy.crypto.ImageCrypto;
import archfixtures.keymaterial.privacy.crypto.TrailHmac;
import archfixtures.keymaterial.privacy.internal.keys.KeyCache;

/** Conforme: a própria privacy monta os serviços e usa as subchaves e o pacote interno. */
public class CryptoWiring {
  public Object[] wire(KeyService keys) {
    keys.subkeys(null).trailHmac();
    new KeyCache().get("x");
    return new Object[] {new FieldCrypto(keys), new TrailHmac(keys), new ImageCrypto(keys)};
  }
}
