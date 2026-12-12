package io.github.okeimind.files;

import java.net.URI;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * URL pré-assinada de PUT. A URL carrega a assinatura e não vai para log.
 *
 * @param url endereço para o PUT do objeto
 * @param expiresAt instante a partir do qual o storage recusa a URL
 * @param storageLocationId id da rota em que o objeto vai ficar
 * @param key chave do objeto no bucket da rota
 */
public record PresignedPut(URI url, Instant expiresAt, UUID storageLocationId, String key) {

  public PresignedPut {
    Objects.requireNonNull(url, "url");
    Objects.requireNonNull(expiresAt, "expiresAt");
    Objects.requireNonNull(storageLocationId, "storageLocationId");
    Objects.requireNonNull(key, "key");
  }

  @Override
  public String toString() {
    return "PresignedPut[expiresAt="
        + expiresAt
        + ", storageLocationId="
        + storageLocationId
        + ", key="
        + key
        + "]";
  }
}
