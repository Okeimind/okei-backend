package archfixtures.storageaccess.envelopes;

import archfixtures.storageaccess.files.StoragePort;

public class DirectUpload {

  public byte[] read(StoragePort storage, String environment, String key) {
    return storage.get(environment, key);
  }
}
