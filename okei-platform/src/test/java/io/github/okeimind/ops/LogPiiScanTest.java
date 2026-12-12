package io.github.okeimind.ops;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import io.github.okeimind.ops.logging.LogFields;
import io.github.okeimind.ops.logging.LogTestData;
import jakarta.servlet.Filter;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublisher;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.slf4j.LoggerFactory;
import org.springframework.boot.logging.logback.StructuredLogEncoder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Varredura do log de aplicação: token de link, segredo de credencial, código de uso único,
 * telefone e e-mail entram em requisições reais por caminho, cabeçalho, corpo e parâmetro,
 * inclusive em requisições que terminam em 4xx e 5xx, e nenhum deles aparece nas linhas de log
 * capturadas, nem literal, nem codificado em URL, nem em base64.
 */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
@Import({LogScanTestController.class, LogPiiScanTest.FailingFilter.class})
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class LogPiiScanTest {

  private static final JsonMapper JSON = JsonMapper.builder().build();

  private final String token = LogTestData.linkToken();
  private final String secret = LogTestData.credentialSecret();
  private final String otp = LogTestData.otp();
  private final String phone = LogTestData.phone();
  private final String email = LogTestData.email();

  private final Map<String, Integer> statusByRequest = new LinkedHashMap<>();

  @LocalServerPort private int port;

  private List<String> lines = List.of();

  @BeforeAll
  void sendRequestsWithSensitiveValues() {
    String credentials =
        """
        {"secret": "%s", "otp": "%s", "phone": "%s", "email": "%s"}
        """
            .formatted(secret, otp, phone, email);
    Map<String, String> bearer = Map.of("Authorization", "Bearer " + secret);

    try (CapturedLogs captured = CapturedLogs.start()) {
      call("link-ok", "GET", "/s/" + token, Map.of(), null);
      call("link-server-error", "GET", "/s/" + token + "?fail=server", Map.of(), null);
      call("link-client-error", "GET", "/s/" + token + "?fail=client", Map.of(), null);
      call("link-unknown-route", "GET", "/s/" + token + "/consent", Map.of(), null);
      call("link-wrong-method", "POST", "/s/" + token, Map.of(), "");
      call("credentials-ok", "POST", "/test/log-scan/credentials", bearer, credentials);
      call(
          "credentials-server-error",
          "POST",
          "/test/log-scan/credentials?fail=server",
          bearer,
          credentials);
      call(
          "credentials-malformed",
          "POST",
          "/test/log-scan/credentials",
          bearer,
          "{\"secret\": \"" + secret + "\", \"otp\": " + otp + ",");
      call("credentials-no-header", "POST", "/test/log-scan/credentials", Map.of(), credentials);
      call("otp-ok", "GET", "/test/log-scan/otp?code=" + otp, Map.of(), null);
      call(
          "otp-type-mismatch",
          "GET",
          "/test/log-scan/otp?code=" + otp + "&attempt=" + token,
          Map.of(),
          null);
      call(
          "filter-error",
          "GET",
          "/test/log-scan/filter?value=" + URLEncoder.encode(phone, StandardCharsets.UTF_8),
          Map.of(),
          null);
      call(phone.substring(1), "GET", "/test/log-scan/otp?code=" + otp, Map.of(), null);
      lines = captured.lines();
    }
  }

  @Test
  void requestsReachedTheExpectedOutcomes() {
    assertThat(statusByRequest)
        .containsEntry("link-ok", 200)
        .containsEntry("link-server-error", 500)
        .containsEntry("link-client-error", 404)
        .containsEntry("link-unknown-route", 404)
        .containsEntry("link-wrong-method", 405)
        .containsEntry("credentials-ok", 202)
        .containsEntry("credentials-server-error", 500)
        .containsEntry("credentials-malformed", 400)
        .containsEntry("credentials-no-header", 400)
        .containsEntry("otp-ok", 200)
        .containsEntry("otp-type-mismatch", 422)
        .containsEntry("filter-error", 500);
  }

  @Test
  void noInjectedValueReachesTheLogs() {
    assertThat(lines).isNotEmpty();
    String output = String.join("", lines);

    Map<String, Set<String>> forms = new LinkedHashMap<>();
    forms.put("link token", formsOf(token));
    forms.put("credential secret", formsOf(secret));
    forms.put("one-time code", formsOf(otp));
    Set<String> phoneForms = formsOf(phone);
    phoneForms.addAll(formsOf(phone.substring(1)));
    forms.put("phone", phoneForms);
    forms.put("email", formsOf(email));

    List<String> found = new ArrayList<>();
    forms.forEach((name, values) ->
        values.stream()
            .filter(output::contains)
            .forEach(value -> found.add(name + " as " + value)));
    assertThat(found).as("injected values found in the logs").isEmpty();
  }

  @Test
  void everyLineIsJsonWithOnlyAllowedFields() {
    for (String line : lines) {
      assertThat(line).endsWith("\n");
      assertThat(line.strip()).doesNotContain("\n");
      JsonNode json = JSON.readTree(line);
      assertThat(LogFields.DEFAULT_ALLOWED).containsAll(json.propertyNames());
    }
  }

  @Test
  void consoleAppenderUsesTheStructuredEncoder() {
    LoggerContext context = (LoggerContext) LoggerFactory.getILoggerFactory();
    Logger root = context.getLogger(Logger.ROOT_LOGGER_NAME);

    assertThat(CapturedLogs.consoleEncoder(root.getAppender("CONSOLE")))
        .isInstanceOf(StructuredLogEncoder.class);
  }

  @Test
  void serverErrorIsLoggedWithRequestIdAndExceptionClassOnly() {
    JsonNode error = lineWithRequestId("link-server-error", "Unhandled exception");

    assertThat(error.get("level").asString()).isEqualTo("ERROR");
    assertThat(error.get("error_type").asString()).isEqualTo("java.lang.IllegalStateException");
    assertThat(error.get("error_stack").asString())
        .startsWith("java.lang.IllegalStateException\n\tat ");
  }

  @Test
  void exceptionThrownInAFilterIsLoggedWithoutItsMessage() {
    assertThat(lines)
        .anySatisfy(line -> {
          JsonNode json = JSON.readTree(line);
          assertThat(json.path("error_type").asString())
              .isEqualTo("java.lang.IllegalStateException");
          assertThat(json.path("error_stack").asString()).contains("FailingFilter");
        });
  }

  @Test
  void phoneAndEmailInAMessageAreMasked() {
    JsonNode phoneLine = lineWithRequestId("credentials-ok", "Verification code sent to");
    JsonNode emailLine = lineWithRequestId("credentials-ok", "Copy of the invitation sent to");

    assertThat(phoneLine.get("message").asString())
        .isEqualTo("Verification code sent to +***********" + phone.substring(phone.length() - 2));
    assertThat(emailLine.get("message").asString())
        .isEqualTo("Copy of the invitation sent to s***@***.com");
  }

  @Test
  void phoneSentAsRequestIdIsMaskedInTheLogs() {
    String digits = phone.substring(1);

    JsonNode line =
        lines.stream()
            .map(JSON::readTree)
            .filter(json -> json.path("message").asString().startsWith("Code checked"))
            .filter(json -> json.path("request_id").asString().endsWith(digits.substring(11)))
            .findFirst()
            .orElseThrow();
    assertThat(line.get("request_id").asString()).isEqualTo("***********" + digits.substring(11));
  }

  private JsonNode lineWithRequestId(String requestId, String messagePrefix) {
    return lines.stream()
        .map(JSON::readTree)
        .filter(json -> requestId.equals(json.path("request_id").asString()))
        .filter(json -> json.path("message").asString().startsWith(messagePrefix))
        .findFirst()
        .orElseThrow(() -> new AssertionError("no line for " + requestId + ": " + messagePrefix));
  }

  /** Forma literal, codificada em URL e em base64 (padrão e URL, com e sem preenchimento). */
  private static Set<String> formsOf(String value) {
    byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
    Set<String> forms = new LinkedHashSet<>();
    forms.add(value);
    forms.add(URLEncoder.encode(value, StandardCharsets.UTF_8));
    forms.add(Base64.getEncoder().encodeToString(bytes));
    forms.add(Base64.getEncoder().withoutPadding().encodeToString(bytes));
    forms.add(Base64.getUrlEncoder().encodeToString(bytes));
    forms.add(Base64.getUrlEncoder().withoutPadding().encodeToString(bytes));
    return forms;
  }

  private void call(
      String requestId, String method, String path, Map<String, String> headers, String body) {
    BodyPublisher publisher =
        body == null ? BodyPublishers.noBody() : BodyPublishers.ofString(body);
    HttpRequest.Builder request =
        HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
            .header("X-Request-Id", requestId)
            .method(method, publisher);
    if (body != null) {
      request.header("Content-Type", "application/json");
    }
    headers.forEach(request::header);
    try (HttpClient client = HttpClient.newHttpClient()) {
      HttpResponse<String> response =
          client.send(request.build(), HttpResponse.BodyHandlers.ofString());
      statusByRequest.put(requestId, response.statusCode());
    } catch (IOException e) {
      throw new IllegalStateException("HTTP call failed", e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("HTTP call interrupted", e);
    }
  }

  /** Filtro que falha com o valor recebido na mensagem da exceção. */
  @TestConfiguration(proxyBeanMethods = false)
  static class FailingFilter {

    @Bean
    FilterRegistrationBean<Filter> failingFilter() {
      Filter filter =
          (request, response, chain) -> {
            throw new IllegalStateException("Rejected value " + request.getParameter("value"));
          };
      FilterRegistrationBean<Filter> registration = new FilterRegistrationBean<>(filter);
      registration.addUrlPatterns("/test/log-scan/filter");
      return registration;
    }
  }
}
