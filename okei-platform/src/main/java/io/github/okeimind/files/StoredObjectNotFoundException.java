package io.github.okeimind.files;

import java.util.UUID;

/** Não há objeto na chave pedida, no bucket da rota. */
public class StoredObjectNotFoundException extends StorageException {

  public StoredObjectNotFoundException(UUID storageLocationId, String key, Throwable cause) {
    super("No stored object at key " + key + " in storage location " + storageLocationId, cause);
  }
}
