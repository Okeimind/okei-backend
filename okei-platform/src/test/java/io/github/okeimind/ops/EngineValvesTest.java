package io.github.okeimind.ops;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.TestRoutesSecurity;
import io.github.okeimind.ops.logging.LogTestData;
import io.github.okeimind.shared.RequestIdValve;
import io.github.okeimind.shared.TestEnvironments;
import jakarta.servlet.ServletException;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Arrays;
import java.util.List;
import org.apache.catalina.Valve;
import org.apache.catalina.connector.Request;
import org.apache.catalina.connector.Response;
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
 * Exceção que sai de uma válvula do motor do Tomcat posta depois da {@link RequestIdValve}. Uma
 * válvula de teste, acrescentada ao motor depois da subida, lança uma exceção com um canário na
 * mensagem só no caminho {@value #FAILING_PATH}.
 *
 * <p>O teste também prende a lista das válvulas de motor do código de produção: quem acrescentar
 * uma válvula ao motor confere a ordem e o {@code request_id} dela e atualiza a lista.
 */
@SpringBootTest(
    webEnvironment = WebEnvironment.RANDOM_PORT,
    properties = TestEnvironments.OUTSIDE_LOCAL_MODE)
@Import({TestRoutesSecurity.class, EngineValvesTest.ThrowingValveOnTheEngine.class})
class EngineValvesTest {

  private static final JsonMapper JSON = JsonMapper.builder().build();

  private static final String FAILING_PATH = "/test/engine-valve/fail";

  /** Mensagem da exceção da válvula de teste, gerada a cada execução. */
  private static final String CANARY = "valve-canary-" + LogTestData.credentialSecret();

  /** Válvulas de motor do código de produção, na ordem, com a válvula básica do Tomcat no fim. */
  private static final List<String> PRODUCTION_ENGINE_VALVES =
      List.of(
          "io.github.okeimind.shared.RequestIdValve",
          "org.apache.catalina.core.StandardEngineValve");

  @LocalServerPort private int port;

  @Autowired private WebServerApplicationContext context;

  @TestConfiguration(proxyBeanMethods = false)
  static class ThrowingValveOnTheEngine {
    @Bean
    ApplicationListener<WebServerInitializedEvent> throwingValve() {
      return event ->
          ((TomcatWebServer) event.getWebServer())
              .getTomcat()
              .getEngine()
              .getPipeline()
              .addValve(new ThrowingValve());
    }
  }

  /** Válvula de teste que lança exceção com o canário na mensagem. */
  static final class ThrowingValve extends ValveBase {

    ThrowingValve() {
      super(true);
    }

    @Override
    public void invoke(Request request, Response response) throws IOException, ServletException {
      if (FAILING_PATH.equals(request.getRequestURI())) {
        throw new IllegalStateException(CANARY);
      }
      getNext().invoke(request, response);
    }
  }

  @Test
  void productionEngineValvesAreTheFixedList() {
    List<String> valves = engineValves();

    assertThat(valves.getFirst()).isEqualTo(RequestIdValve.class.getName());
    assertThat(valves.indexOf(ThrowingValve.class.getName()))
        .as("test valve after the request id valve")
        .isGreaterThan(valves.indexOf(RequestIdValve.class.getName()));
    assertThat(valves.stream().filter(name -> !name.equals(ThrowingValve.class.getName())))
        .containsExactlyElementsOf(PRODUCTION_ENGINE_VALVES);
  }

  @Test
  void exceptionFromAnEngineValveCarriesTheRequestIdAndNotItsMessage() {
    List<String> lines;
    HttpResponse<String> response;
    try (CapturedLogs captured = CapturedLogs.start()) {
      response = get(FAILING_PATH);
      lines = captured.lines();
    }

    assertThat(response.statusCode()).isEqualTo(500);
    String requestId = response.headers().firstValue("X-Request-Id").orElse(null);
    assertThat(requestId).as("X-Request-Id of the 500").isNotBlank();
    JsonNode line =
        lines.stream()
            .map(JSON::readTree)
            .filter(json ->
                "java.lang.IllegalStateException".equals(json.path("error_type").asString()))
            .findFirst()
            .orElseThrow(() -> new AssertionError("no line for the valve exception: " + lines));
    assertThat(line.path("logger").asString()).startsWith("org.apache.catalina.");
    assertThat(line.path("request_id").asString()).isEqualTo(requestId);
    assertThat(String.join("", lines)).doesNotContain(CANARY);
    assertThat(response.body()).doesNotContain(CANARY);
    assertThat(response.headers().map().toString()).doesNotContain(CANARY);
  }

  @Test
  void requestThatDoesNotFailPassesThroughTheTestValve() {
    HttpResponse<String> response = get("/actuator/health");

    assertThat(response.statusCode()).isEqualTo(200);
    assertThat(response.headers().firstValue("X-Request-Id")).isPresent();
  }

  private List<String> engineValves() {
    Valve[] valves =
        ((TomcatWebServer) context.getWebServer())
            .getTomcat()
            .getEngine()
            .getPipeline()
            .getValves();
    return Arrays.stream(valves).map(valve -> valve.getClass().getName()).toList();
  }

  private HttpResponse<String> get(String path) {
    HttpRequest request =
        HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).GET().build();
    try (HttpClient client = HttpClient.newHttpClient()) {
      return client.send(request, HttpResponse.BodyHandlers.ofString());
    } catch (IOException e) {
      throw new IllegalStateException("HTTP call failed", e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("HTTP call interrupted", e);
    }
  }
}
