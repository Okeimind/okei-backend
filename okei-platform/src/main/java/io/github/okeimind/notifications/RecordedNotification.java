package io.github.okeimind.notifications;

import java.time.Instant;
import java.util.UUID;

/**
 * Notificação gravada na terceira fase do envio, sem o código e sem o destino em claro.
 *
 * @param id id da notificação
 * @param signerId signatário a quem a mensagem foi
 * @param channel canal
 * @param type tipo de mensagem
 * @param maskedDestination destino mascarado
 * @param status {@code sent} ou {@code failed}
 * @param statusAt instante da gravação
 */
public record RecordedNotification(
    UUID id,
    UUID signerId,
    NotificationChannel channel,
    NotificationType type,
    String maskedDestination,
    NotificationStatus status,
    Instant statusAt) {

  /** Sem o destino, nem mascarado. */
  @Override
  public String toString() {
    return "RecordedNotification[id=" + id + ", status=" + status.value() + "]";
  }
}
