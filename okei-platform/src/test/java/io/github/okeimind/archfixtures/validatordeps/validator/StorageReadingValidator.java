package io.github.okeimind.archfixtures.validatordeps.validator;

import io.github.okeimind.archfixtures.validatordeps.files.StoragePort;

/** Isca: depende da porta de storage. */
public class StorageReadingValidator {

  private final StoragePort storage;

  public StorageReadingValidator(StoragePort storage) {
    this.storage = storage;
  }
}
