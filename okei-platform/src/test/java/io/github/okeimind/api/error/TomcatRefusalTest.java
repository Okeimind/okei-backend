package io.github.okeimind.api.error;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.api.ApiRole;
import io.github.okeimind.ops.CapturedLogs;
import io.github.okeimind.ops.logging.LogTestData;
import io.github.okeimind.shared.TestEnvironments;
import jakarta.servlet.ServletException;
import java.io.IOException;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.apache.catalina.Valve;
import org.apache.catalina.connector.Request;
import org.apache.catalina.connector.Response;
import org.apache.catalina.valves.ErrorReportValve;
import org.apache.catalina.valves.ValveBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.tomcat.TomcatWebServer;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.boot.web.server.context.WebServerInitializedEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Requisição que o Tomcat recusa antes da cadeia de filtros sai no modelo de erro: JSON com {@code
 * request_id}, {@code X-Request-Id} com um UUIDv7 gerado, sem HTML, sem nome nem versão do servidor
 * e sem eco do que foi enviado. O teste fala com o servidor real por soquete cru, porque o cliente
 * HTTP comum recusa montar essas requisições.
 *
 * <p>Uma válvula-isca no motor, depois da de request id, lança exceção num caminho só: a resposta
 * sai 500 no modelo, com o mesmo {@code request_id} no corpo, no cabeçalho e na linha de log.
 */
@SpringBootTest(
    webEnvironment = WebEnvironment.RANDOM_PORT,
    properties = {TestEnvironments.OUTSIDE_LOCAL_MODE, TestEnvironments.LOOPBACK_ONLY})
@Import(TomcatRefusalTest.ThrowingValveOnTheEngine.class)
@ApiRole
class TomcatRefusalTest {

  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final String FAILING_PATH = "/v1/test/refusal/valve-failure";

  @LocalServerPort private int port;

  @Autowired private WebServerApplicationContext context;

  private final String canary = "canario" + LogTestData.letters(16);

  @TestConfiguration(proxyBeanMethods = false)
  static class ThrowingValveOnTheEngine {
    @Bean
    ApplicationListener<WebServerInitializedEvent> refusalThrowingValve() {
      return event ->
          ((TomcatWebServer) event.getWebServer())
              .getTomcat()
              .getEngine()
              .getPipeline()
              .addValve(new ThrowingValve());
    }
  }

  /** Válvula-isca que lança exceção, com texto que não pode sair na resposta. */
  static final class ThrowingValve extends ValveBase {

    ThrowingValve() {
      super(true);
    }

    @Override
    public void invoke(Request request, Response response) throws IOException, ServletException {
      if (FAILING_PATH.equals(request.getRequestURI())) {
        throw new IllegalStateException("valve failure " + request.getHeader("X-Canary"));
      }
      getNext().invoke(request, response);
    }
  }

  @Test
  void everyRefusalBeforeTheFiltersAnswersInTheErrorModel() {
    String line = " HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n";
    Map<String, String> requests = new LinkedHashMap<>();
    requests.put(
        "control character in a header",
        "GET /v1/test" + line + "X-Request-Id: " + canary + "\u001b\r\n\r\n");
    requests.put("invalid header name", "GET /v1/test" + line + "Bad Name: " + canary + "\r\n\r\n");
    requests.put(
        "header above the limit",
        "GET /v1/test" + line + "X-Big: " + canary.repeat(1_000) + "\r\n\r\n");
    requests.put("request line above the limit", "GET /v1/" + canary.repeat(1_000) + line + "\r\n");
    requests.put("invalid percent-encoding", "GET /v1/" + canary + "%zz" + line + "\r\n");
    requests.put("control character in the path", "GET /v1/" + canary + "\u0001" + line + "\r\n");
    requests.put("unknown method", "F" + canary + " /v1/test" + line + "\r\n");
    requests.put("method with a separator", "G(T /v1/test" + line + "\r\n");

    requests.forEach((name, request) -> {
      RawResponse response = RawResponse.of(send(request));

      assertThat(response.status()).as(name).isBetween(400, 499);
      assertInTheErrorModel(name, response);
    });
  }

  @Test
  void exceptionFromAnEngineValveAnswersInTheErrorModelWithTheRequestIdOfTheLog() {
    List<String> lines;
    RawResponse response;
    try (CapturedLogs captured = CapturedLogs.start()) {
      response =
          RawResponse.of(
              send(
                  "GET "
                      + FAILING_PATH
                      + " HTTP/1.1\r\nHost: localhost\r\nX-Canary: "
                      + canary
                      + "\r\nConnection: close\r\n\r\n"));
      lines = captured.lines();
    }

    assertThat(response.status()).isEqualTo(500);
    assertInTheErrorModel("valve", response);
    assertThat(response.json().get("error").get("code").asString()).isEqualTo("internal_error");
    JsonNode line =
        lines.stream()
            .map(JSON::readTree)
            .filter(json ->
                "java.lang.IllegalStateException".equals(json.path("error_type").asString()))
            .findFirst()
            .orElseThrow(() -> new AssertionError("no line for the valve exception: " + lines));
    assertThat(line.path("request_id").asString()).isEqualTo(response.header("X-Request-Id"));
    assertThat(String.join("", lines)).doesNotContain(canary);
  }

  @Test
  void theHostHasOnlyTheJsonErrorValve() {
    Valve[] valves =
        ((TomcatWebServer) context.getWebServer()).getTomcat().getHost().getPipeline().getValves();

    assertThat(Arrays.stream(valves).filter(ErrorReportValve.class::isInstance))
        .extracting(valve -> valve.getClass().getName())
        .containsExactly(JsonErrorReportValve.class.getName());
  }

  private void assertInTheErrorModel(String name, RawResponse response) {
    assertThat(response.header("Content-Type")).as(name).isEqualTo("application/json");
    String requestId = response.header("X-Request-Id");
    assertThat(requestId).as(name).isNotNull();
    assertThat(UUID.fromString(requestId).version()).as(name).isEqualTo(7);
    JsonNode body = response.json();
    assertThat(body.get("request_id").asString()).as(name).isEqualTo(requestId);
    assertThat(body.get("error").get("code").asString()).as(name).matches("[a-z_]+");
    assertThat(body.get("error").get("fields")).as(name).isEmpty();
    assertThat(response.text()).as(name).doesNotContain(canary, "<html", "Tomcat", "Apache");
    assertThat(response.header("Server")).as(name).isNull();
  }

  private String send(String request) {
    try (Socket socket = new Socket("localhost", port)) {
      socket.setSoTimeout(10_000);
      OutputStream out = socket.getOutputStream();
      out.write(request.getBytes(StandardCharsets.ISO_8859_1));
      out.flush();
      return new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    } catch (IOException error) {
      throw new IllegalStateException("Raw HTTP call failed", error);
    }
  }

  /** Resposta crua: linha de status, cabeçalhos e corpo. */
  record RawResponse(int status, Map<String, String> headers, String body, String text) {

    static RawResponse of(String text) {
      int end = text.indexOf("\r\n\r\n");
      String head = end < 0 ? text : text.substring(0, end);
      Map<String, String> headers = new LinkedHashMap<>();
      for (String line : head.split("\r\n")) {
        int colon = line.indexOf(':');
        if (colon > 0) {
          headers.put(line.substring(0, colon).toLowerCase(), line.substring(colon + 1).strip());
        }
      }
      return new RawResponse(
          Integer.parseInt(text.substring(9, 12)),
          headers,
          end < 0 ? "" : text.substring(end + 4),
          text);
    }

    String header(String name) {
      return headers.get(name.toLowerCase());
    }

    JsonNode json() {
      return JSON.readTree(body);
    }
  }
}
