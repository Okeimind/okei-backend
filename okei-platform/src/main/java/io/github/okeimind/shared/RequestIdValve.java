package io.github.okeimind.shared;

import jakarta.servlet.ServletException;
import java.io.IOException;
import java.util.Objects;
import org.apache.catalina.connector.Request;
import org.apache.catalina.connector.Response;
import org.apache.catalina.valves.ValveBase;
import org.slf4j.MDC;

/**
 * Válvula do motor do Tomcat que põe o request id no MDC antes da cadeia de filtros e o tira depois
 * que o Tomcat termina a requisição.
 *
 * <p>O Tomcat registra a exceção que sai de um filtro depois que a cadeia de filtros terminou. Com
 * o MDC limpo só pelo {@link RequestIdFilter}, essa linha sairia sem {@code request_id}. A válvula
 * escolhe o id pela mesma regra do filtro e grava o atributo da requisição, que o filtro reusa; o
 * id do log e o do cabeçalho {@code X-Request-Id} são o mesmo. No fim, a válvula limpa o MDC da
 * thread inteiro, e nenhuma chave passa para a requisição seguinte.
 */
public final class RequestIdValve extends ValveBase {

  private final UuidV7Generator ids;

  public RequestIdValve(UuidV7Generator ids) {
    super(true);
    this.ids = Objects.requireNonNull(ids, "ids");
  }

  @Override
  public void invoke(Request request, Response response) throws IOException, ServletException {
    String id = RequestIdFilter.idFor(request, ids);
    request.setAttribute(RequestId.ATTRIBUTE, id);
    MDC.put(RequestId.MDC_KEY, id);
    try {
      getNext().invoke(request, response);
    } finally {
      MDC.clear();
    }
  }
}
