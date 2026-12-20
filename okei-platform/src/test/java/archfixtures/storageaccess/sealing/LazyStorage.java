package archfixtures.storageaccess.sealing;

import archfixtures.storageaccess.files.StoragePort;
import java.util.function.Supplier;

public class LazyStorage {

  private final Supplier<StoragePort> storage;

  public LazyStorage(Supplier<StoragePort> storage) {
    this.storage = storage;
  }

  public Supplier<StoragePort> storage() {
    return storage;
  }
}
