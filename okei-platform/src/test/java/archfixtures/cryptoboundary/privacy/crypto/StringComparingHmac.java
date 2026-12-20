package archfixtures.cryptoboundary.privacy.crypto;

/** Isca: compara o HMAC em hexadecimal com String.equals. */
public class StringComparingHmac {
  public boolean matches(String expected, String received) {
    return expected.equals(received);
  }
}
