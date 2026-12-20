package io.github.okeimind.audit;

import java.util.Objects;

/**
 * Evento gravado pelo {@code append}: o escopo completo (ambiente, tipo e id), o {@code seq}, o
 * hash e o tipo do evento. O {@code seq} é o mesmo que o outbox usa como {@code sequence}.
 */
public record AppendedEvent(
    String environment, AuditScope scope, long seq, String hash, String type) {

  public AppendedEvent {
    Objects.requireNonNull(environment, "environment");
    Objects.requireNonNull(scope, "scope");
    Objects.requireNonNull(hash, "hash");
    Objects.requireNonNull(type, "type");
  }
}
