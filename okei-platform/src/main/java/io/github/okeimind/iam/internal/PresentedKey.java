package io.github.okeimind.iam.internal;

import io.github.okeimind.iam.SecretHash;
import java.util.Objects;

/**
 * Chave recebida no cabeçalho, já analisada: o ambiente que o prefixo indica, o {@code key_id} e o
 * SHA-256 do segredo. O segredo em texto não fica guardado aqui.
 *
 * <p>O {@link #toString()} não mostra o {@code key_id} nem o hash.
 */
final class PresentedKey {

  private final String environment;
  private final String keyId;
  private final SecretHash secretHash;

  PresentedKey(String environment, String keyId, SecretHash secretHash) {
    this.environment = Objects.requireNonNull(environment, "environment");
    this.keyId = Objects.requireNonNull(keyId, "keyId");
    this.secretHash = Objects.requireNonNull(secretHash, "secretHash");
  }

  /** Ambiente que o prefixo indica: {@code production} ou {@code sandbox}. */
  String environment() {
    return environment;
  }

  String keyId() {
    return keyId;
  }

  SecretHash secretHash() {
    return secretHash;
  }

  @Override
  public String toString() {
    return "PresentedKey[redacted]";
  }
}
