package archfixtures.keystoreaccess.privacy.internal.keys;

/** Imita o pool de conexões do keystore. */
public class KeystoreDatabase {

  public String url() {
    return "jdbc:postgresql://keystore.example.test/okei_keystore";
  }
}
