package archfixtures.iamrandom.iam.internal;

import java.security.SecureRandom;
import java.util.HexFormat;

public class SecureKeyIds {
  private final SecureRandom random = new SecureRandom();

  String next() {
    byte[] bytes = new byte[16];
    random.nextBytes(bytes);
    return HexFormat.of().formatHex(bytes);
  }
}
