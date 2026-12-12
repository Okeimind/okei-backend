package archfixtures.secretcompare.envelopes;

import java.util.Arrays;

/** Cumpre a regra: fora do {@code iam}, comparar bytes não é comparar o segredo. */
public class ChecksumMatcher {

  boolean same(byte[] left, byte[] right) {
    return Arrays.equals(left, right);
  }
}
