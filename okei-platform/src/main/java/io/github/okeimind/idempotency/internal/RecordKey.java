package io.github.okeimind.idempotency.internal;

import io.github.okeimind.idempotency.IdempotencyKey;
import java.util.Objects;
import java.util.UUID;

/**
 * Escopo de uma chave de idempotência: ambiente, dono, método, modelo da rota e chave. É o que o
 * índice único compara e o que a trava consultiva deriva. O {@link #toString()} não mostra nada.
 *
 * @param environment {@code production} ou {@code sandbox}
 * @param owner dono da chave, vindo do ator da requisição
 * @param method método HTTP
 * @param route modelo da rota, como {@code /v1/envelopes/{id}/cancel}
 * @param key chave recebida
 */
public record RecordKey(
    String environment, Owner owner, String method, String route, IdempotencyKey key) {

  public RecordKey {
    Objects.requireNonNull(environment, "environment");
    Objects.requireNonNull(owner, "owner");
    Objects.requireNonNull(method, "method");
    Objects.requireNonNull(route, "route");
    Objects.requireNonNull(key, "key");
  }

  /** Dono da chave: a conta da credencial de conta, ou a organização da credencial dela. */
  public record Owner(String type, UUID id) {

    public static final String ACCOUNT = "account";
    public static final String ORGANIZATION = "organization";

    public Owner {
      if (!ACCOUNT.equals(type) && !ORGANIZATION.equals(type)) {
        throw new IllegalArgumentException("unknown owner type");
      }
      Objects.requireNonNull(id, "id");
    }

    @Override
    public String toString() {
      return "Owner[redacted]";
    }
  }

  @Override
  public String toString() {
    return "RecordKey[redacted]";
  }
}
