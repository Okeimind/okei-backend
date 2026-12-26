package io.github.okeimind.shared;

import static io.github.okeimind.shared.HttpCalls.json;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.TestRoutesSecurity;
import io.github.okeimind.api.error.OwnReason;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import tools.jackson.databind.JsonNode;

/** Respostas de erro da API, pelo servidor real, no modelo estruturado. */
@SpringBootTest(
    webEnvironment = WebEnvironment.RANDOM_PORT,
    properties = {TestEnvironments.OUTSIDE_LOCAL_MODE, TestEnvironments.LOOPBACK_ONLY})
@Import({KernelTestController.class, TestRoutesSecurity.class, ErrorModelTest.SignersReason.class})
class ErrorModelTest {

  /** O motivo próprio que o validador dos signatários usa, declarado na tabela. */
  @TestConfiguration(proxyBeanMethods = false)
  static class SignersReason {

    @Bean
    OwnReason emailOrPhoneRequired() {
      return OwnReason.ofCode("email_or_phone_required", "email_or_phone_required");
    }
  }

  @LocalServerPort private int port;

  private HttpCalls http;

  @BeforeEach
  void setUp() {
    http = new HttpCalls(port);
  }

  @Test
  void invalidBodyIsRejectedWithTheFieldNamed() {
    HttpResponse<String> response =
        http.postJson(
            "/test/kernel/signers",
            """
            {"signers": [
              {"name": "Ana Teste", "email": "ana@example.com"},
              {"name": "Bruno Teste"}
            ]}
            """);

    assertThat(response.statusCode()).isEqualTo(422);
    assertThat(response.headers().firstValue("Content-Type"))
        .hasValueSatisfying(type -> assertThat(type).startsWith("application/json"));
    JsonNode error = json(response).get("error");
    assertThat(error.get("code").asString()).isEqualTo("validation_failed");
    assertThat(error.get("message").asString()).isNotBlank();
    assertThat(error.get("fields")).hasSize(1);
    assertThat(error.get("fields").get(0).get("field").asString()).isEqualTo("signers[1]");
    assertThat(error.get("fields").get(0).get("reason").asString())
        .isEqualTo("email_or_phone_required");
  }

  @Test
  void everyInvalidFieldIsListedWithItsReason() {
    HttpResponse<String> response =
        http.postJson("/test/kernel/signers", "{\"signers\": [{\"name\": \" \"}]}");

    assertThat(response.statusCode()).isEqualTo(422);
    JsonNode fields = json(response).get("error").get("fields");
    assertThat(fields)
        .extracting(field -> field.get("field").asString() + ":" + field.get("reason").asString())
        .containsExactlyInAnyOrder(
            "signers[0].name:required", "signers[0]:email_or_phone_required");
  }

  @Test
  void constraintCodeOfAValidatorGivesTheReasonOfTheContract() {
    HttpResponse<String> response = http.postJson("/test/kernel/signers", "{\"signers\": []}");

    JsonNode field = json(response).get("error").get("fields").get(0);
    assertThat(field.get("field").asString()).isEqualTo("signers");
    assertThat(field.get("reason").asString()).isEqualTo("required");
  }

  @Test
  void validBodyPasses() {
    HttpResponse<String> response =
        http.postJson(
            "/test/kernel/signers", "{\"signers\": [{\"name\": \"Ana\", \"phone\": \"+5500\"}]}");

    assertThat(response.statusCode()).isEqualTo(200);
  }

  @Test
  void missingParameterIsAValidationFailureNamingTheParameter() {
    HttpResponse<String> response = http.get("/test/kernel/search");

    assertValidationFailure(response, "limit", "required");
  }

  @Test
  void parameterOfTheWrongTypeIsAValidationFailureNamingTheParameter() {
    HttpResponse<String> response = http.get("/test/kernel/search?limit=ten");

    assertValidationFailure(response, "limit", "invalid_format");
  }

  @Test
  void invalidPercentEncodingInTheQueryIsABadRequest() {
    String response = http.rawGet("/test/kernel/search?limit=%ZZ");

    assertThat(response).startsWith("HTTP/1.1 400 ");
    assertThat(response).contains("\"code\":\"bad_request\"").contains("\"request_id\":\"");
  }

  @Test
  void malformedJsonIsABadRequest() {
    HttpResponse<String> response = http.postJson("/test/kernel/signers", "{\"signers\": [");

    assertThat(response.statusCode()).isEqualTo(400);
    assertCode(response, "bad_request");
  }

  @Test
  void domainExceptionKeepsItsStatusAndCode() {
    HttpResponse<String> response = http.get("/test/kernel/conflict");

    assertThat(response.statusCode()).isEqualTo(409);
    assertCode(response, "envelope_not_cancellable");
    assertThat(json(response).get("error").get("message").asString()).isEqualTo("Não cancelável.");
    assertThat(json(response).get("error").get("fields")).isEmpty();
    assertThat(response.headers().firstValue("Retry-After")).isEmpty();
  }

  @Test
  void domainExceptionWithRetryAfterSendsTheHeaderInWholeSeconds() {
    HttpResponse<String> response = http.get("/test/kernel/rate-limited");

    assertThat(response.statusCode()).isEqualTo(429);
    assertCode(response, "rate_limited");
    assertThat(response.headers().firstValue("Retry-After")).contains("2");
  }

  @Test
  void unexpectedExceptionIsAnInternalErrorWithoutDetails() {
    HttpResponse<String> response = http.get("/test/kernel/boom");

    assertThat(response.statusCode()).isEqualTo(500);
    assertCode(response, "internal_error");
    assertThat(response.body()).doesNotContain("unexpected failure in test", "IllegalState");
  }

  @Test
  void unknownRouteIsNotFound() {
    HttpResponse<String> response = http.get("/no/such/route");

    assertThat(response.statusCode()).isEqualTo(404);
    assertCode(response, "not_found");
  }

  @Test
  void wrongMethodIsMethodNotAllowed() {
    HttpResponse<String> response = http.delete("/test/kernel/ok");

    assertThat(response.statusCode()).isEqualTo(405);
    assertCode(response, "method_not_allowed");
    assertThat(response.headers().firstValue("Allow")).isPresent();
  }

  @Test
  void containerErrorPageUsesTheSameModel() {
    HttpResponse<String> response = http.get("/test/kernel/container-error/503");

    assertThat(response.statusCode()).isEqualTo(503);
    assertCode(response, "service_unavailable");
    assertThat(json(response).get("error").get("fields")).isEmpty();
  }

  @Test
  void containerServerErrorIsAnInternalError() {
    HttpResponse<String> response = http.get("/test/kernel/container-error/502");

    assertThat(response.statusCode()).isEqualTo(502);
    assertCode(response, "internal_error");
  }

  @Test
  void containerClientErrorKeepsItsStatusCode() {
    HttpResponse<String> response = http.get("/test/kernel/container-error/404");

    assertThat(response.statusCode()).isEqualTo(404);
    assertCode(response, "not_found");
  }

  private static void assertValidationFailure(
      HttpResponse<String> response, String field, String reason) {
    assertThat(response.statusCode()).isEqualTo(422);
    assertCode(response, "validation_failed");
    JsonNode fields = json(response).get("error").get("fields");
    assertThat(fields).hasSize(1);
    assertThat(fields.get(0).get("field").asString()).isEqualTo(field);
    assertThat(fields.get(0).get("reason").asString()).isEqualTo(reason);
  }

  private static void assertCode(HttpResponse<String> response, String code) {
    assertThat(json(response).get("error").get("code").asString()).isEqualTo(code);
  }
}
