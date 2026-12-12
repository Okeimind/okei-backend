package archfixtures.iamrandom.shared;

import java.util.UUID;

public class UuidV7Generator {
  public UUID next() {
    return new UUID(0, 0);
  }
}
