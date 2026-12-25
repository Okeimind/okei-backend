package io.github.okeimind.shared.outbound;

import org.jspecify.annotations.Nullable;

/**
 * Resposta recebida de uma troca em que o chamador precisa do corpo.
 *
 * @param status código de status
 * @param body corpo da resposta 2xx; vazio nos outros códigos, que não têm o corpo lido
 * @param retryAfter valor cru do {@code Retry-After}, texto do destino
 */
@SuppressWarnings("ArrayRecordComponent")
public record OutboundReply(int status, byte[] body, @Nullable String retryAfter) {

  /** Sem o corpo nem texto do destino. */
  @Override
  public String toString() {
    return "OutboundReply[status=" + status + ", bytes=" + body.length + "]";
  }
}
