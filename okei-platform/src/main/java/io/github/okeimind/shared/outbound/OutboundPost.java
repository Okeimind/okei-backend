package io.github.okeimind.shared.outbound;

import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Pedido {@code POST} de saída.
 *
 * @param url destino, já lido pelo {@link OutboundUrl}
 * @param contentType tipo do corpo
 * @param headers cabeçalhos do chamador; os do transporte são do cliente e não se trocam
 * @param body corpo, enviado como está
 */
@SuppressWarnings("ArrayRecordComponent")
public record OutboundPost(
    OutboundUrl url, String contentType, Map<String, String> headers, byte[] body) {

  private static final Set<String> TRANSPORT_HEADERS =
      Set.of(
          "host",
          "connection",
          "content-length",
          "content-type",
          "transfer-encoding",
          "accept-encoding",
          "user-agent",
          "expect",
          "upgrade",
          "te",
          "trailer");

  public OutboundPost {
    headers = Map.copyOf(headers);
    headers.forEach((name, value) -> {
      if (!name.matches("[A-Za-z0-9-]+")
          || TRANSPORT_HEADERS.contains(name.toLowerCase(Locale.ROOT))) {
        throw new IllegalArgumentException("header name not allowed");
      }
      if (value.chars().anyMatch(c -> c < 0x20 || c > 0x7e)) {
        throw new IllegalArgumentException("header value not allowed");
      }
    });
  }

  /** Sem o destino, os cabeçalhos e o corpo. */
  @Override
  public String toString() {
    return "OutboundPost[headers=" + headers.size() + ", bytes=" + body.length + "]";
  }
}
