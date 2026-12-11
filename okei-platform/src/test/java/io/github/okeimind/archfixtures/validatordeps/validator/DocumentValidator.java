package io.github.okeimind.archfixtures.validatordeps.validator;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

public class DocumentValidator {

  public byte[] digest(byte[] document) throws NoSuchAlgorithmException {
    return MessageDigest.getInstance("SHA-256").digest(document);
  }
}
