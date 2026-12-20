package archfixtures.boundary.envelopes;

import archfixtures.boundary.tenancy.environment.EnvironmentStorageAccess;

public class EnvironmentStorageUser {

  public byte[] read(EnvironmentStorageAccess access) {
    return access.get("sandbox/x");
  }
}
