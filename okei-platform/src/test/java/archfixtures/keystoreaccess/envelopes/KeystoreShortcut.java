package archfixtures.keystoreaccess.envelopes;

import archfixtures.keystoreaccess.privacy.internal.keys.KeystoreDatabase;

/** Isca: outro módulo abre o keystore direto. */
public class KeystoreShortcut {
  private final KeystoreDatabase keystore = new KeystoreDatabase();

  public String where() {
    return keystore.url();
  }
}
