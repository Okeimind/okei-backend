package archfixtures.validatordeps.shared;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

public final class Hashing {

  private Hashing() {}

  public static byte[] sha256(byte[] data) throws NoSuchAlgorithmException {
    return MessageDigest.getInstance("SHA-256").digest(data);
  }
}
