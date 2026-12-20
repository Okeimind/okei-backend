package archfixtures.storageaccess.files.adapters.s3;

import archfixtures.storageaccess.files.StoragePort;

public class BucketConfiguration {

  public StoragePort storagePort() {
    return new BucketAdapter();
  }
}
