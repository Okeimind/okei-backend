package archfixtures.storageaccess.tenancy.environment;

import archfixtures.storageaccess.files.StoragePort;

public class EnvironmentStorageAccess {

  private final StoragePort storage;

  public EnvironmentStorageAccess(StoragePort storage) {
    this.storage = storage;
  }

  public byte[] get(String scopeEnvironment, String key) {
    return storage.get(scopeEnvironment, key);
  }
}
