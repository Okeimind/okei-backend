package archfixtures.keystoreaccess.privacy;

import archfixtures.keystoreaccess.privacy.internal.keys.KeystoreDatabase;

/** Cumpre a regra: a privacy usa o keystore. */
public class KeyService {
  private final KeystoreDatabase keystore = new KeystoreDatabase();

  public String where() {
    return keystore.url();
  }
}
