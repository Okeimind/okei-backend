package archfixtures.keymaterial.envelopes;

import archfixtures.keymaterial.privacy.KeyService;
import java.util.UUID;

/** Isca: pede as subchaves ao serviço de chaves fora da privacy. */
public class SubkeysReader {
  private final KeyService keys;

  public SubkeysReader(KeyService keys) {
    this.keys = keys;
  }

  public Object read(UUID keyRef) {
    return keys.subkeys(keyRef);
  }
}
