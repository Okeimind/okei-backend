package archfixtures.secretcompare.iam.internal;

import java.util.Arrays;

/** Isca: compara o hash com {@code Arrays.mismatch}. */
public class ArraysMismatchCheck {

  boolean check(byte[] presented, byte[] stored) {
    return Arrays.mismatch(presented, stored) < 0;
  }
}
