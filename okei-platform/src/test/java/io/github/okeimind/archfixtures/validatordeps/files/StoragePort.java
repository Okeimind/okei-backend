package io.github.okeimind.archfixtures.validatordeps.files;

public interface StoragePort {

  byte[] read(String key);
}
