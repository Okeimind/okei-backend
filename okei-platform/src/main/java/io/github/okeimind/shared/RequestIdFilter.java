package io.github.okeimind.shared;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpFilter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Objects;
import org.slf4j.MDC;

/**
 * Dá um request id a toda requisição e o devolve no cabeçalho {@code X-Request-Id} de toda
 * resposta, inclusive as de erro.
 *
 * <p>Usa o valor recebido quando {@link RequestId#isAcceptable} aceita; senão, gera um UUIDv7. O id
 * fica no atributo {@link RequestId#ATTRIBUTE} da requisição e no MDC, com a chave {@code
 * request_id}, enquanto a requisição é processada. Quando o id já está no atributo, gravado pela
 * {@link RequestIdValve} ou num despacho anterior, como o de erro do container, o filtro o reusa.
 */
public final class RequestIdFilter extends HttpFilter {

  private static final long serialVersionUID = 1L;

  private final transient UuidV7Generator ids;

  public RequestIdFilter(UuidV7Generator ids) {
    this.ids = Objects.requireNonNull(ids, "ids");
  }

  @Override
  protected void doFilter(
      HttpServletRequest request, HttpServletResponse response, FilterChain chain)
      throws IOException, ServletException {
    String id = idFor(request, ids);
    request.setAttribute(RequestId.ATTRIBUTE, id);
    response.setHeader(RequestId.HEADER, id);
    String previous = MDC.get(RequestId.MDC_KEY);
    MDC.put(RequestId.MDC_KEY, id);
    try {
      chain.doFilter(request, response);
    } finally {
      if (previous == null) {
        MDC.remove(RequestId.MDC_KEY);
      } else {
        MDC.put(RequestId.MDC_KEY, previous);
      }
    }
  }

  /**
   * Id da requisição: o do atributo, quando já foi escolhido; senão, o {@code X-Request-Id}
   * recebido quando {@link RequestId#isAcceptable} aceita; senão, um UUIDv7 novo.
   */
  static String idFor(HttpServletRequest request, UuidV7Generator ids) {
    return RequestId.of(request)
        .orElseGet(() -> {
          String received = request.getHeader(RequestId.HEADER);
          return RequestId.isAcceptable(received) ? received : ids.next().toString();
        });
  }
}
