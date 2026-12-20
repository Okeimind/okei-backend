package archfixtures.storageaccess.sealing;

import archfixtures.storageaccess.files.adapters.s3.BucketAdapter;

public class AdapterShortcut {

  public byte[] read(BucketAdapter adapter) {
    return adapter.get("sandbox", "sandbox/x");
  }
}
