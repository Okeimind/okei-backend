package io.github.okeimind.idempotency.internal;

import io.github.okeimind.shared.DomainException;
import io.github.okeimind.shared.ErrorStatus;
import java.time.Duration;
import java.util.List;

/** Erros da idempotência, sem dado do recurso, da outra requisição nem da chave. */
final class IdempotencyErrors {

  static final String KEY_IN_USE = "idempotency_key_in_use";
  static final String KEY_REUSED = "idempotency_key_reused";
  static final String RESOURCE_UNAVAILABLE = "idempotency_resource_unavailable";

  /** Espera sugerida ao cliente quando a chave está em processamento. */
  static final Duration RETRY_AFTER = Duration.ofSeconds(1);

  private IdempotencyErrors() {}

  /** 409: outra requisição com a mesma chave ainda está em processamento. */
  static DomainException inUse() {
    return new DomainException(
        ErrorStatus.CONFLICT,
        KEY_IN_USE,
        "Outra requisição com esta chave de idempotência está em processamento.",
        List.of(),
        RETRY_AFTER);
  }

  /** 422: a chave já foi usada com outro pedido. */
  static DomainException reused() {
    return new DomainException(
        ErrorStatus.UNPROCESSABLE_CONTENT,
        KEY_REUSED,
        "A chave de idempotência já foi usada com outro pedido.");
  }

  /** 409: o recurso da chave não está disponível, sem dizer se existe. */
  static DomainException resourceUnavailable() {
    return new DomainException(
        ErrorStatus.CONFLICT,
        RESOURCE_UNAVAILABLE,
        "O recurso desta chave de idempotência não está disponível.");
  }
}
