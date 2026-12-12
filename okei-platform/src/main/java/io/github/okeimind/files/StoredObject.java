package io.github.okeimind.files;

import java.util.Objects;
import java.util.UUID;

/**
 * Referência a um objeto gravado.
 *
 * @param storageLocationId id da linha de {@code storage_location} usada na gravação
 * @param key chave do objeto no bucket da rota
 */
public record StoredObject(UUID storageLocationId, String key) {

  public StoredObject {
    Objects.requireNonNull(storageLocationId, "storageLocationId");
    Objects.requireNonNull(key, "key");
  }
}
