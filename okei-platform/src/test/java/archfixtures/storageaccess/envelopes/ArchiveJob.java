package archfixtures.storageaccess.envelopes;

import archfixtures.storageaccess.envelopes.internal.UploadBridge;

public class ArchiveJob {

  public byte[] run(UploadBridge bridge) {
    return bridge.read("production", "production/x");
  }
}
