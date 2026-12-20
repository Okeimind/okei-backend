package io.github.okeimind.audit.internal;

import io.github.okeimind.audit.ActorType;
import io.github.okeimind.audit.AuditScope;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * Evento da trilha sem o campo hash: tudo o que o hash cobre. O instante precisa estar em
 * milissegundos inteiros, que é a precisão gravada e a do texto hasheado.
 *
 * @param prevHash hash do evento anterior, nulo só no {@code seq} 1
 * @param accountId conta do evento, nula só no escopo {@code organization}
 * @param onBehalfOf conta em nome da qual o ator agiu, ou nulo
 * @param data dados do evento, nos tipos aceitos pela JCS
 */
public record HashedEvent(
    UUID organizationId,
    @Nullable UUID accountId,
    String environment,
    AuditScope scope,
    long seq,
    @Nullable String prevHash,
    String type,
    Instant occurredAt,
    ActorType actorType,
    String actorId,
    @Nullable UUID onBehalfOf,
    Map<String, ? extends @Nullable Object> data) {

  public HashedEvent {
    Objects.requireNonNull(organizationId, "organizationId");
    Objects.requireNonNull(environment, "environment");
    Objects.requireNonNull(scope, "scope");
    Objects.requireNonNull(type, "type");
    Objects.requireNonNull(occurredAt, "occurredAt");
    Objects.requireNonNull(actorType, "actorType");
    Objects.requireNonNull(actorId, "actorId");
    Objects.requireNonNull(data, "data");
    if (seq < 1) {
      throw new IllegalArgumentException("seq must be positive");
    }
    if ((seq == 1) != (prevHash == null)) {
      throw new IllegalArgumentException("prev_hash must be null exactly on the first event");
    }
    if (occurredAt.getNano() % 1_000_000 != 0) {
      throw new IllegalArgumentException("occurred_at must have whole milliseconds");
    }
  }

  /** Hash do evento, pelo {@link EventHash}. */
  public String hash() {
    return EventHash.of(this);
  }
}
