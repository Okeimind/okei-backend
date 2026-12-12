package archfixtures.secretcompare.iam.internal;

import java.security.MessageDigest;

/** Cumpre a regra: o comparador único, com {@code MessageDigest.isEqual}. */
public class SecretComparator {

  boolean matches(byte[] presented, byte[] stored) {
    return MessageDigest.isEqual(presented, stored);
  }
}
