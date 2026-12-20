package archfixtures.verifiernet.audit.verify;

import archfixtures.verifiernet.shared.Hashing;

/** Verificador que só calcula: a regra o aceita. */
public class OfflineVerifier {

  public int check(byte[] data) {
    return Hashing.of(data);
  }
}
