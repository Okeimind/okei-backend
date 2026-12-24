package archfixtures.validatordeps.shared;

import archfixtures.validatordeps.shared.adapters.worm.DirectoryWorm;

/** Classe de shared que usa um adaptador da WORM. */
public class ArchivedDocuments {
  private final DirectoryWorm worm = new DirectoryWorm();

  public byte[] read(String key) {
    return worm.read(key);
  }
}
