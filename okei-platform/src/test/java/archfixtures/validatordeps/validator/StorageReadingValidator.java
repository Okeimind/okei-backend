package archfixtures.validatordeps.validator;

import archfixtures.validatordeps.files.StoragePort;

/** Isca: depende da porta de storage. */
public class StorageReadingValidator {

  private final StoragePort storage;

  public StorageReadingValidator(StoragePort storage) {
    this.storage = storage;
  }
}
