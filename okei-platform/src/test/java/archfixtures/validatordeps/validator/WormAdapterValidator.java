package archfixtures.validatordeps.validator;

import archfixtures.validatordeps.shared.adapters.worm.DirectoryWorm;

/** Isca: usa o adaptador local da WORM direto. */
public class WormAdapterValidator {
  private final DirectoryWorm worm = new DirectoryWorm();

  public byte[] read(String key) {
    return worm.read(key);
  }
}
