package io.github.okeimind.archfixtures.validatordeps.validator;

import io.github.okeimind.archfixtures.validatordeps.sealing.KmsPort;

/** Isca: depende da porta de KMS. */
public class KmsSigningValidator {

  private final KmsPort kms;

  public KmsSigningValidator(KmsPort kms) {
    this.kms = kms;
  }
}
