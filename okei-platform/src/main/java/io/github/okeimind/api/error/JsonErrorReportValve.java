package io.github.okeimind.api.error;

import io.github.okeimind.shared.RequestId;
import io.github.okeimind.shared.UuidV7Generator;
import java.io.IOException;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import org.apache.catalina.connector.Request;
import org.apache.catalina.connector.Response;
import org.apache.catalina.valves.ErrorReportValve;
import org.apache.coyote.ActionCode;
import org.jspecify.annotations.Nullable;
import org.springframework.http.MediaType;
import tools.jackson.databind.json.JsonMapper;

/**
 * Válvula de erro do host do Tomcat, no lugar do {@link ErrorReportValve}, que responderia em HTML.
 * Responde no modelo de erro, em JSON, toda recusa que o Tomcat produz antes da aplicação (linha ou
 * cabeçalho que o analisador recusa, caminho inválido) e todo erro que chega ao host sem corpo.
 *
 * <p>O id da requisição é o que a válvula de request id gravou, quando ela rodou; senão, um UUIDv7
 * novo. Vai no cabeçalho {@code X-Request-Id} e no corpo. A resposta não traz HTML, nome nem versão
 * do servidor, nem nada do que o cliente enviou. Nada é registrado no log.
 */
public final class JsonErrorReportValve extends ErrorReportValve {

  private final UuidV7Generator ids;
  private final JsonMapper json;

  public JsonErrorReportValve(UuidV7Generator ids, JsonMapper json) {
    this.ids = Objects.requireNonNull(ids, "ids");
    this.json = Objects.requireNonNull(json, "json");
    setShowReport(false);
    setShowServerInfo(false);
  }

  @Override
  protected void report(Request request, Response response, @Nullable Throwable throwable) {
    int status = response.getStatus();
    if (status < 400 || response.getContentWritten() > 0 || !response.setErrorReported()) {
      return;
    }
    AtomicBoolean ioAllowed = new AtomicBoolean(true);
    response.getCoyoteResponse().action(ActionCode.IS_IO_ALLOWED, ioAllowed);
    if (!ioAllowed.get()) {
      return;
    }
    String id = RequestId.of(request).orElseGet(() -> ids.next().toString());
    request.setAttribute(RequestId.ATTRIBUTE, id);
    try {
      byte[] body = json.writeValueAsBytes(ErrorResponses.forStatus(request, status));
      response.resetBuffer();
      response.setHeader(RequestId.HEADER, id);
      response.setContentType(MediaType.APPLICATION_JSON_VALUE);
      response.setContentLength(body.length);
      response.getOutputStream().write(body);
      response.finishResponse();
    } catch (IOException | IllegalStateException error) {
      // A conexão caiu ou a resposta já começou: não há o que escrever.
    }
  }
}
