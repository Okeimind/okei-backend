package io.github.okeimind.iam;

import java.util.Objects;

/**
 * Resultado de {@link ApiKeys#generate(String)}: o ambiente, o {@code key_id} público, a chave
 * inteira e o hash do segredo.
 *
 * <p>O {@link #toString()} mostra só o ambiente: nem a chave, nem o hash, nem o {@code key_id}.
 */
public record GeneratedApiKey(String environment, String keyId, ApiKey key, SecretHash secretHash) {

  public GeneratedApiKey {
    Objects.requireNonNull(environment, "environment");
    Objects.requireNonNull(keyId, "keyId");
    Objects.requireNonNull(key, "key");
    Objects.requireNonNull(secretHash, "secretHash");
  }

  @Override
  public String toString() {
    return "GeneratedApiKey[environment=" + environment + ", key=redacted]";
  }
}
