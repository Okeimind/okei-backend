package archfixtures.storageaccess.envelopes;

import archfixtures.storageaccess.files.ObjectKeys;
import archfixtures.storageaccess.tenancy.environment.EnvironmentStorageAccess;

public class DocumentArchive {

  private final EnvironmentStorageAccess access;

  public DocumentArchive(EnvironmentStorageAccess access) {
    this.access = access;
  }

  public byte[] read(String environment, String key) {
    return access.get(environment, ObjectKeys.requireValid(key));
  }
}
