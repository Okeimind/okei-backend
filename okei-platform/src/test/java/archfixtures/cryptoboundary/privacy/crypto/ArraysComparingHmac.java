package archfixtures.cryptoboundary.privacy.crypto;

import java.util.Arrays;

/** Isca: compara o HMAC com Arrays.equals, que para no primeiro byte diferente. */
public class ArraysComparingHmac {
  public boolean matches(String expected, String received) {
    return Arrays.equals(expected.getBytes(), received.getBytes());
  }
}
