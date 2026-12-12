package archfixtures.keystoreaccess.envelopes;

import archfixtures.keystoreaccess.privacy.KeyService;

/** Cumpre a regra: usa o serviço público da privacy. */
public class EnvelopeKeys {
  private final KeyService keys = new KeyService();

  public String where() {
    return keys.where();
  }
}
