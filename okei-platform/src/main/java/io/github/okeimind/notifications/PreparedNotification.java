package io.github.okeimind.notifications;

import java.util.Objects;
import java.util.UUID;

/**
 * Mensagem montada na primeira fase do envio, com o destino e o código em claro. Só existe na
 * memória da execução do job.
 *
 * @param signerId signatário a quem a mensagem vai
 * @param request pedido que vai à porta
 */
public record PreparedNotification(UUID signerId, NotificationRequest request) {

  public PreparedNotification {
    Objects.requireNonNull(signerId, "signerId");
    Objects.requireNonNull(request, "request");
  }

  @Override
  public String toString() {
    return "PreparedNotification[hidden]";
  }
}
