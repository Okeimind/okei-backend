package archfixtures.secretcompare.iam.internal;

import java.security.MessageDigest;

/** Isca: um segundo comparador, mesmo com {@code MessageDigest.isEqual}. */
public class SecondDigestCheck {

  boolean check(byte[] presented, byte[] stored) {
    return MessageDigest.isEqual(presented, stored);
  }
}
