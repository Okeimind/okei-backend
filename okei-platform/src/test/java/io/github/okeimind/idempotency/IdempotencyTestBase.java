package io.github.okeimind.idempotency;

import io.github.okeimind.api.ApiRole;
import io.github.okeimind.api.ratelimit.RateLimitHeaders;
import io.github.okeimind.idempotency.IdempotencyTestConfiguration.RecordingDataSource;
import io.github.okeimind.idempotency.internal.LockKeyDerivation;
import io.github.okeimind.shared.MutableClock;
import io.github.okeimind.shared.TestEnvironments;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import javax.sql.DataSource;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Base dos testes de idempotência: a aplicação inteira, com servidor HTTP real em porta livre, a
 * cadeia de segurança de produção, o banco de {@link IdempotencyTestDatabase} como {@code app_api},
 * o relógio simulado e o controller de teste.
 */
@SpringBootTest(
    webEnvironment = WebEnvironment.RANDOM_PORT,
    properties = {TestEnvironments.OUTSIDE_LOCAL_MODE, TestEnvironments.LOOPBACK_ONLY})
@Import(IdempotencyTestConfiguration.class)
@ApiRole
abstract class IdempotencyTestBase {

  static final String WIDGETS = "/v1/test/idempotency/widgets";
  static final String OTHER_WIDGETS = "/v1/test/idempotency/other-widgets";
  static final String KEY = "Idempotency-Key";

  private static final JsonMapper JSON = JsonMapper.builder().build();

  @LocalServerPort int port;

  @Autowired MutableClock clock;

  @Autowired TestHolds holds;

  @Autowired LockKeyDerivation lockKeyDerivation;

  @Autowired DataSource dataSource;

  SwitchableLockKeys lockKeys;

  final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

  IdempotencyTestDatabase db;

  @BeforeEach
  void setUpIdempotencyTest() {
    db = IdempotencyTestDatabase.get();
    lockKeys = (SwitchableLockKeys) lockKeyDerivation;
    db.clearRecordsAndWidgets();
    lockKeys.use(SwitchableLockKeys.Mode.PRODUCTION);
    clock.set(IdempotencyTestDatabase.START);
  }

  RecordingDataSource recording() {
    return (RecordingDataSource) dataSource;
  }

  static Map<String, String> headers(String authorization, String... pairs) {
    Map<String, String> headers = new LinkedHashMap<>();
    headers.put("Authorization", authorization);
    headers.put("Content-Type", "application/json");
    for (int i = 0; i < pairs.length; i += 2) {
      headers.put(pairs[i], pairs[i + 1]);
    }
    return headers;
  }

  HttpResponse<String> post(String path, Map<String, String> headers, @Nullable String body) {
    return send("POST", path, headers, body);
  }

  HttpResponse<String> send(
      String method, String path, Map<String, String> headers, @Nullable String body) {
    try {
      return client.send(
          request(method, path, headers, body), HttpResponse.BodyHandlers.ofString());
    } catch (IOException error) {
      throw new IllegalStateException("HTTP call failed", error);
    } catch (InterruptedException error) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("HTTP call interrupted", error);
    }
  }

  CompletableFuture<HttpResponse<String>> sendAsync(
      String method, String path, Map<String, String> headers, @Nullable String body) {
    return client.sendAsync(
        request(method, path, headers, body), HttpResponse.BodyHandlers.ofString());
  }

  private HttpRequest request(
      String method, String path, Map<String, String> headers, @Nullable String body) {
    HttpRequest.Builder builder =
        HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
            .timeout(Duration.ofSeconds(20))
            .method(
                method,
                body == null
                    ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofString(body));
    headers.forEach(builder::header);
    return builder.build();
  }

  static String widget(String label) {
    return "{\"label\": \"" + label + "\"}";
  }

  static JsonNode json(HttpResponse<String> response) {
    return JSON.readTree(response.body());
  }

  static String id(HttpResponse<String> response) {
    return json(response).path("id").asString();
  }

  static String code(HttpResponse<String> response) {
    return json(response).path("error").path("code").asString();
  }

  /** Corpo sem o request id, para comparar respostas. */
  static String bodyWithoutRequestId(HttpResponse<String> response) {
    String requestId = response.headers().firstValue("X-Request-Id").orElse("");
    return response.body().replace(requestId, "<request-id>");
  }

  /** Cabeçalhos sem o request id, sem a data e sem as fichas restantes do limite. */
  static Map<String, java.util.List<String>> headersWithoutRequestId(
      HttpResponse<String> response) {
    Map<String, java.util.List<String>> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
    headers.putAll(response.headers().map());
    headers.remove("X-Request-Id");
    headers.remove("Date");
    // Fichas restantes e espera dependem só do que a credencial já consumiu, não do recurso.
    headers.remove(RateLimitHeaders.REMAINING);
    headers.remove(RateLimitHeaders.RESET);
    return headers;
  }
}
