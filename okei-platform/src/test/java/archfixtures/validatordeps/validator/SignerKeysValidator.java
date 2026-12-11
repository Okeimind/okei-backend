package archfixtures.validatordeps.validator;

import archfixtures.validatordeps.privacy.SignerKeys;

/** Isca: usa o cliente do keystore em {@code privacy}. */
public class SignerKeysValidator {

  private final SignerKeys keys = new SignerKeys();
}
