package io.github.okeimind.shared;

import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.List;
import java.util.Objects;
import org.apache.catalina.connector.Request;
import org.apache.catalina.connector.Response;
import org.apache.catalina.valves.ValveBase;
import org.slf4j.MDC;
import tools.jackson.databind.json.JsonMapper;

/**
 * Válvula do motor do Tomcat que põe o request id no MDC antes da cadeia de filtros e o tira depois
 * que o Tomcat termina a requisição.
 *
 * <p>O Tomcat registra a exceção que sai de um filtro depois que a cadeia de filtros terminou. Com
 * o MDC limpo só pelo {@link RequestIdFilter}, essa linha sairia sem {@code request_id}. A válvula
 * escolhe o id pela mesma regra do filtro e grava o atributo da requisição, que o filtro reusa; o
 * id do log e o do cabeçalho {@code X-Request-Id} são o mesmo. No fim, a válvula limpa o MDC da
 * thread inteiro, e nenhuma chave passa para a requisição seguinte.
 *
 * <p>A exceção que sai de uma válvula do motor posta depois desta não chega à cadeia de filtros nem
 * ao tratamento de erro do contexto. A válvula a registra no log do motor com o MDC ainda de pé,
 * com a exceção anexada, e responde 500 no modelo de erro ({@code internal_error}), com o {@code
 * request_id} no corpo e no {@code X-Request-Id}. A mensagem da exceção não vai à resposta. A
 * {@link IOException} passa, como antes: o Tomcat trata a conexão.
 *
 * <p>Um {@link Error} que sai de uma válvula posta depois desta é registrado do mesmo jeito, sem a
 * mensagem, e a resposta ainda não confirmada vira 500 com o {@code X-Request-Id}, sem corpo.
 * Depois a válvula relança o erro, e o Tomcat segue com o tratamento dele para a conexão e a
 * thread, enviando o 500. Quando a resposta já foi confirmada, só a linha de log leva o {@code
 * request_id}.
 */
public final class RequestIdValve extends ValveBase {

  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final String MESSAGE = "Erro interno do servidor.";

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
    } catch (RuntimeException | ServletException e) {
      failed(response, id, e, true);
    } catch (Error e) {
      failed(response, id, e, false);
      throw e;
    } finally {
      MDC.clear();
    }
  }

  /**
   * Registra a falha e, com a resposta aberta, põe o 500 com o {@code X-Request-Id}. O corpo no
   * modelo de erro só vai quando a válvula encerra a falha; com o {@link Error} relançado, o Tomcat
   * termina a resposta.
   */
  private void failed(Response response, String id, Throwable e, boolean withBody) {
    containerLog.error("Exception processing the request in an engine valve", e);
    if (!response.isCommitted()) {
      response.reset();
      response.setStatus(HttpServletResponse.SC_INTERNAL_SERVER_ERROR);
      response.setHeader(RequestId.HEADER, id);
      if (!withBody) {
        return;
      }
      byte[] body =
          JSON.writeValueAsBytes(
              new ErrorResponse(
                  new ErrorDetail(ErrorCodes.INTERNAL_ERROR, MESSAGE, List.of()), id));
      response.setContentType("application/json");
      response.setContentLength(body.length);
      try {
        response.getOutputStream().write(body);
      } catch (IOException ignored) {
        // A conexão caiu: não há a quem responder.
      }
    }
  }
}
