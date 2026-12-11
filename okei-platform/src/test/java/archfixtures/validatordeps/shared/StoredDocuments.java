package archfixtures.validatordeps.shared;

import archfixtures.validatordeps.files.FileReader;

public class StoredDocuments {

  private final FileReader reader = new FileReader();

  public byte[] read(String key) {
    return reader.read(key);
  }
}
