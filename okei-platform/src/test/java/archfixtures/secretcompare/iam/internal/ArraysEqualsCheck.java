package archfixtures.secretcompare.iam.internal;

import java.util.Arrays;

/** Isca: compara o hash com {@code Arrays.equals}, que para na primeira diferença. */
public class ArraysEqualsCheck {

  boolean check(byte[] presented, byte[] stored) {
    return Arrays.equals(presented, stored);
  }
}
