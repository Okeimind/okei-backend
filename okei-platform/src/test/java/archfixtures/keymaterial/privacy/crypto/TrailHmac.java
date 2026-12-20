package archfixtures.keymaterial.privacy.crypto;

import archfixtures.keymaterial.privacy.KeyService;

/** HMAC da trilha da isca: montado só pela privacy. */
public class TrailHmac {
  public TrailHmac(KeyService keys) {
    keys.toString();
  }

  public String hmac(String value) {
    return value;
  }
}
