package io.github.okeimind.webhooks;

import java.util.Objects;
import java.util.UUID;

/**
 * Evento gravado no outbox: o {@code event_id}, o envelope, o {@code sequence} (o {@code seq} da
 * trilha) e o tipo.
 */
public record OutboxEvent(UUID eventId, UUID envelopeId, long sequence, String type) {

  public OutboxEvent {
    Objects.requireNonNull(eventId, "eventId");
    Objects.requireNonNull(envelopeId, "envelopeId");
    Objects.requireNonNull(type, "type");
  }
}
