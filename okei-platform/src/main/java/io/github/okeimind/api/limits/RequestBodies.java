package io.github.okeimind.api.limits;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpHeaders;

/** Presença de corpo na requisição, vista pelos cabeçalhos e sem ler nada dele. */
final class RequestBodies {

  private RequestBodies() {}

  /**
   * Há corpo quando o {@code Content-Length} é maior que zero ou há {@code Transfer-Encoding}. O
   * corpo em pedaços conta mesmo quando não traz nenhum byte, porque só a leitura diria isso.
   */
  static boolean isPresent(HttpServletRequest request) {
    return request.getContentLengthLong() > 0
        || request.getHeader(HttpHeaders.TRANSFER_ENCODING) != null;
  }
}
