package archfixtures.keymaterial.envelopes;

import archfixtures.keymaterial.privacy.KeyService;
import archfixtures.keymaterial.privacy.crypto.TrailHmac;
import java.util.function.Function;

/** Isca: monta o HMAC da trilha por referência ao construtor. */
public class OwnTrailHmac {
  public TrailHmac build(KeyService keys) {
    Function<KeyService, TrailHmac> factory = TrailHmac::new;
    return factory.apply(keys);
  }
}
