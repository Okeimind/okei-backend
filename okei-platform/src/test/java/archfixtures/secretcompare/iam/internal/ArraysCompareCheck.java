package archfixtures.secretcompare.iam.internal;

import java.util.Arrays;

/** Isca: compara o hash com {@code Arrays.compare}. */
public class ArraysCompareCheck {

  boolean check(byte[] presented, byte[] stored) {
    return Arrays.compare(presented, stored) == 0;
  }
}
