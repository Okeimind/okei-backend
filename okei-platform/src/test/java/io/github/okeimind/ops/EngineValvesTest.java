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
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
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
 * Exceção e {@link Error} que saem de uma válvula do motor do Tomcat posta depois da {@link
 * RequestIdValve}. Uma válvula de teste, acrescentada ao motor depois da subida, lança uma exceção
 * com um canário na mensagem no caminho {@value #FAILING_PATH}, um {@link AssertionError} com o
 * canário em {@value #ASSERTION_ERROR_PATH} e um {@link StackOverflowError} de recursão em {@value
 * #STACK_OVERFLOW_PATH}.
 *
 * <p>O teste também prende a lista das válvulas de motor do código de produção: quem acrescentar
 * uma válvula ao motor confere a ordem e o {@code request_id} dela e atualiza a lista.
 */
@SpringBootTest(
    webEnvironment = WebEnvironment.RANDOM_PORT,
    properties = {TestEnvironments.OUTSIDE_LOCAL_MODE, TestEnvironments.LOOPBACK_ONLY})
@Import({TestRoutesSecurity.class, EngineValvesTest.ThrowingValveOnTheEngine.class})
class EngineValvesTest {

  private static final JsonMapper JSON = JsonMapper.builder().build();

  private static final String FAILING_PATH = "/test/engine-valve/fail";

  private static final String ASSERTION_ERROR_PATH = "/test/engine-valve/assertion-error";

  private static final String STACK_OVERFLOW_PATH = "/test/engine-valve/stack-overflow";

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
      String path = request.getRequestURI();
      if (FAILING_PATH.equals(path)) {
        throw new IllegalStateException(CANARY);
      }
      if (ASSERTION_ERROR_PATH.equals(path)) {
        throw new AssertionError(CANARY);
      }
      if (STACK_OVERFLOW_PATH.equals(path)) {
        recurse(0);
      }
      getNext().invoke(request, response);
    }

    /** Recursão sem fim, que termina num {@link StackOverflowError} de verdade. */
    private static int recurse(int depth) {
      return recurse(depth + 1) + 1;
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

  /**
   * O {@link AssertionError} sai da válvula de teste antes de qualquer escrita, com a resposta
   * ainda aberta: a {@link RequestIdValve} registra a linha com o {@code request_id}, responde 500
   * com o {@code X-Request-Id} e relança o erro para o Tomcat.
   */
  @Test
  void assertionErrorFromAnEngineValveCarriesTheRequestIdAndNotItsMessage() {
    ValveCall call = callAndCapture(ASSERTION_ERROR_PATH);

    assertThat(call.response()).as("response to the request").isNotNull();
    assertThat(call.response().statusCode()).isEqualTo(500);
    assertThat(call.response().headers().firstValue("X-Request-Id"))
        .as("X-Request-Id of the 500")
        .contains(call.requestId());
    assertThat(call.response().body()).doesNotContain(CANARY);
    assertThat(call.response().headers().map().toString()).doesNotContain(CANARY);
    assertErrorLoggedWithTheRequestId(call, "java.lang.AssertionError");
    assertRethrownToTheContainer(call, "java.lang.AssertionError");
  }

  /**
   * O {@link StackOverflowError} nasce no fundo da recursão e chega à {@link RequestIdValve} com a
   * pilha já desfeita, e o registro tem pilha para rodar. A resposta ainda está aberta e sai com o
   * {@code X-Request-Id}; se o contêiner fechasse a conexão sem resposta, o teste conferiria só o
   * log, e diz isso na falha.
   */
  @Test
  void stackOverflowErrorFromAnEngineValveCarriesTheRequestId() {
    ValveCall call = callAndCapture(STACK_OVERFLOW_PATH);

    assertErrorLoggedWithTheRequestId(call, "java.lang.StackOverflowError");
    assertRethrownToTheContainer(call, "java.lang.StackOverflowError");
    if (call.response() == null) {
      throw new AssertionError(
          "the container closed the connection without a response; only the log was checked",
          call.failure());
    }
    assertThat(call.response().statusCode()).isEqualTo(500);
    assertThat(call.response().headers().firstValue("X-Request-Id"))
        .as("X-Request-Id of the 500")
        .contains(call.requestId());
  }

  private record ValveCall(
      String requestId, HttpResponse<String> response, Exception failure, List<String> lines) {}

  /** Chama o caminho com um {@code X-Request-Id} próprio e devolve a resposta e o log capturado. */
  private ValveCall callAndCapture(String path) {
    String requestId = UUID.randomUUID().toString();
    HttpRequest request =
        HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
            .header("X-Request-Id", requestId)
            .timeout(Duration.ofSeconds(20))
            .GET()
            .build();
    HttpResponse<String> response = null;
    Exception failure = null;
    List<String> lines;
    try (CapturedLogs captured = CapturedLogs.start()) {
      try (HttpClient client =
          HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build()) {
        response = client.send(request, HttpResponse.BodyHandlers.ofString());
      } catch (IOException e) {
        failure = e;
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException("HTTP call interrupted", e);
      }
      lines = captured.lines();
    }
    return new ValveCall(requestId, response, failure, lines);
  }

  private static void assertErrorLoggedWithTheRequestId(ValveCall call, String errorType) {
    List<JsonNode> errors =
        call.lines().stream()
            .map(JSON::readTree)
            .filter(json -> errorType.equals(json.path("error_type").asString()))
            .toList();
    assertThat(errors).as("lines for the " + errorType + ": " + call.lines()).isNotEmpty();
    assertThat(errors)
        .as("line for the " + errorType + " with the request id")
        .anySatisfy(json -> {
          assertThat(json.path("request_id").asString()).isEqualTo(call.requestId());
          assertThat(json.path("logger").asString()).startsWith("org.apache.catalina.");
        });
    assertThat(String.join("", call.lines())).doesNotContain(CANARY);
  }

  /**
   * O Tomcat só escreve a própria linha do erro, pelo {@code Http11Processor}, quando a válvula
   * relança o {@link Error}. Essa linha sai sem {@code request_id}, porque a válvula já limpou o
   * MDC, e sem a mensagem do erro.
   */
  private static void assertRethrownToTheContainer(ValveCall call, String errorType) {
    assertThat(call.lines().stream().map(JSON::readTree))
        .as("line of the Http11Processor for the rethrown " + errorType + ": " + call.lines())
        .anySatisfy(json -> {
          assertThat(json.path("logger").asString())
              .isEqualTo("org.apache.coyote.http11.Http11Processor");
          assertThat(json.path("error_type").asString()).isEqualTo(errorType);
        });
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
