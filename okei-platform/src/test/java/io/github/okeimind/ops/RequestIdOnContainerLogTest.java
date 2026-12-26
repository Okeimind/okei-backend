package io.github.okeimind.ops;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.TestRoutesSecurity;
import io.github.okeimind.ops.logging.LogTestData;
import io.github.okeimind.shared.TestEnvironments;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.Executor;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.tomcat.TomcatWebServer;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.annotation.Import;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * A linha que o Tomcat escreve para a exceção que sai de um filtro leva o request id da resposta, e
 * o MDC não passa de uma requisição para a seguinte. O Tomcat roda com uma thread só, para que as
 * requisições e a leitura do MDC aconteçam na mesma thread.
 */
@SpringBootTest(
    webEnvironment = WebEnvironment.RANDOM_PORT,
    properties = {
      TestEnvironments.OUTSIDE_LOCAL_MODE,
      TestEnvironments.LOOPBACK_ONLY,
      "server.tomcat.threads.max=1",
      "server.tomcat.threads.min-spare=1"
    })
@Import({
  LogScanTestController.class,
  LogPiiScanTest.FailingFilters.class,
  TestRoutesSecurity.class
})
class RequestIdOnContainerLogTest {

  private static final JsonMapper JSON = JsonMapper.builder().build();

  private static final String CONTAINER_LOGGERS = "org.apache.catalina.";

  @LocalServerPort private int port;

  @Autowired private WebServerApplicationContext context;

  @Test
  void containerLineForAFilterExceptionCarriesTheRequestIdOfTheResponse() {
    List<JsonNode> lines;
    String requestId;
    try (CapturedLogs captured = CapturedLogs.start()) {
      requestId = requestIdOf(get("/test/log-scan/filter?value=x"));
      lines = parse(captured.lines());
    }

    JsonNode containerLine = containerLine(lines);
    assertThat(containerLine.path("request_id").asString()).isEqualTo(requestId);
  }

  @Test
  void nextRequestOnTheSameThreadDoesNotInheritTheRequestId() throws Exception {
    List<JsonNode> lines;
    String failedId;
    String nextId;
    ThreadState afterFailure;
    try (CapturedLogs captured = CapturedLogs.start()) {
      failedId = requestIdOf(get("/test/log-scan/filter?value=x"));
      afterFailure = onTheContainerThread();
      nextId = requestIdOf(get("/test/log-scan/otp?code=" + LogTestData.otp()));
      lines = parse(captured.lines());
    }

    JsonNode containerLine = containerLine(lines);
    JsonNode nextLine =
        lines.stream()
            .filter(json -> json.path("message").asString().startsWith("Code checked"))
            .findFirst()
            .orElseThrow(() -> new AssertionError("no line for the next request"));
    assertThat(afterFailure.thread()).isEqualTo(containerLine.path("thread").asString());
    assertThat(nextLine.path("thread").asString()).isEqualTo(afterFailure.thread());
    assertThat(afterFailure.mdc()).as("MDC left on the thread").isNullOrEmpty();
    assertThat(nextId).isNotEqualTo(failedId);
    assertThat(nextLine.path("request_id").asString()).isEqualTo(nextId);
  }

  private static JsonNode containerLine(List<JsonNode> lines) {
    return lines.stream()
        .filter(json -> json.path("logger").asString().startsWith(CONTAINER_LOGGERS))
        .filter(
            json -> "java.lang.IllegalStateException".equals(json.path("error_type").asString()))
        .findFirst()
        .orElseThrow(() -> new AssertionError("no container line for the filter exception"));
  }

  /** Nome da thread do Tomcat e o MDC dela, lidos entre duas requisições. */
  private record ThreadState(String thread, Map<String, String> mdc) {}

  private ThreadState onTheContainerThread() throws Exception {
    Executor executor =
        ((TomcatWebServer) context.getWebServer())
            .getTomcat()
            .getConnector()
            .getProtocolHandler()
            .getExecutor();
    Callable<ThreadState> read =
        () -> new ThreadState(Thread.currentThread().getName(), MDC.getCopyOfContextMap());
    FutureTask<ThreadState> task = new FutureTask<>(read);
    executor.execute(task);
    return task.get(10, TimeUnit.SECONDS);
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

  private static String requestIdOf(HttpResponse<String> response) {
    return response.headers().firstValue("X-Request-Id").orElseThrow();
  }

  private static List<JsonNode> parse(List<String> lines) {
    return lines.stream().map(JSON::readTree).toList();
  }
}
