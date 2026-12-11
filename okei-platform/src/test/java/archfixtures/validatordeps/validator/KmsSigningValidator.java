package archfixtures.validatordeps.validator;

import archfixtures.validatordeps.sealing.KmsPort;

/** Isca: depende da porta de KMS. */
public class KmsSigningValidator {

  private final KmsPort kms;

  public KmsSigningValidator(KmsPort kms) {
    this.kms = kms;
  }
}
