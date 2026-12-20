package archfixtures.storageaccess.envelopes.internal;

import archfixtures.storageaccess.files.StoragePort;

public class UploadBridge {

  private final StoragePort storage;

  public UploadBridge(StoragePort storage) {
    this.storage = storage;
  }

  public byte[] read(String environment, String key) {
    return storage.get(environment, key);
  }
}
