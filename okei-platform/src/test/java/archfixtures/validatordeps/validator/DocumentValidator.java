package archfixtures.validatordeps.validator;

import archfixtures.validatordeps.shared.Hashing;
import java.security.NoSuchAlgorithmException;

public class DocumentValidator {

  public byte[] digest(byte[] document) throws NoSuchAlgorithmException {
    return Hashing.sha256(document);
  }
}
