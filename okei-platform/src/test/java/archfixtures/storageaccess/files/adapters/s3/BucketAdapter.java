package archfixtures.storageaccess.files.adapters.s3;

import archfixtures.storageaccess.files.StoragePort;

public class BucketAdapter implements StoragePort {

  @Override
  public byte[] get(String environment, String key) {
    return new byte[0];
  }
}
