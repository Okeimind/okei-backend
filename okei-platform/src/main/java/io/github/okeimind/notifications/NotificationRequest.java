package io.github.okeimind.notifications;

import java.util.Map;
import java.util.Objects;

/**
 * Pedido de envio de uma mensagem.
 *
 * @param channel canal da mensagem, o mesmo do destino
 * @param type tipo de mensagem, que escolhe o modelo
 * @param destination quem recebe
 * @param parameters valores do modelo, por nome; o adaptador recusa nome fora da lista do modelo
 */
public record NotificationRequest(
    NotificationChannel channel,
    NotificationType type,
    Destination destination,
    Map<String, OneTimeCode> parameters) {

  public NotificationRequest {
    Objects.requireNonNull(channel, "channel");
    Objects.requireNonNull(type, "type");
    Objects.requireNonNull(destination, "destination");
    parameters = Map.copyOf(parameters);
    if (destination.channel() != channel) {
      throw new IllegalArgumentException("the destination does not belong to the channel");
    }
  }

  /** Só o canal e o tipo. */
  @Override
  public String toString() {
    return "NotificationRequest[channel=" + channel.value() + ", type=" + type.value() + "]";
  }
}
