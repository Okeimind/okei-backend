package io.github.okeimind.api.validation;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.api.ApiProbe;
import io.github.okeimind.api.ApiRole;
import io.github.okeimind.ops.logging.LogTestData;
import io.github.okeimind.shared.TestEnvironments;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Bean Validation pela {@code /v1} real: o provedor está no classpath, e o DTO com {@code NotBlank}
 * recebido por {@code @Valid} recusa o corpo inválido com 422 {@code validation_failed}, o motivo
 * em snake_case e o {@code request_id}, sem devolver nenhum valor enviado e sem chamar o método do
 * controller. Sem o provedor, a restrição seria ignorada e o corpo inválido passaria.
 */
@SpringBootTest(
    webEnvironment = WebEnvironment.RANDOM_PORT,
    properties = TestEnvironments.OUTSIDE_LOCAL_MODE)
@Import({ApiProbe.class, BeanValidationTestController.class})
@ApiRole
class BeanValidationContextTest {

  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final String NOTES = "/v1/test/validation/notes";
  private static final SecureRandom RANDOM = new SecureRandom();

  private final HttpClient client = HttpClient.newHttpClient();

  @LocalServerPort private int port;

  @BeforeEach
  void reset() {
    BeanValidationTestController.CALLS.set(0);
  }

  @Test
  void validBodyReachesTheController() throws Exception {
    HttpResponse<String> response = post("{\"label\": \"contrato\"}", Map.of());

    assertThat(response.statusCode()).isEqualTo(201);
    assertThat(BeanValidationTestController.CALLS).hasValue(1);
  }

  @Test
  void blankFieldIsRefusedWithNotBlankAndTheRequestId() throws Exception {
    HttpResponse<String> response = post("{\"label\": \" \\t \"}", Map.of());

    JsonNode body = refused(response);
    assertThat(fields(body)).containsExactly("label:not_blank");
  }

  @Test
  void missingFieldIsRefusedWithNotBlank() throws Exception {
    HttpResponse<String> response = post("{}", Map.of());

    assertThat(fields(refused(response))).containsExactly("label:not_blank");
  }

  @Test
  void refusalListsEveryInvalidFieldAndEchoesNoValue() throws Exception {
    String canary = "c" + HexFormat.of().formatHex(bytes(16));
    HttpResponse<String> response =
        post("{\"label\": \"\", \"note\": \"%s\"}".formatted(canary), Map.of());

    JsonNode body = refused(response);
    assertThat(fields(body)).containsExactlyInAnyOrder("label:not_blank", "note:size");
    assertThat(response.body()).doesNotContain(canary).doesNotContain(canary.substring(0, 12));
    for (JsonNode field : body.get("error").get("fields")) {
      assertThat(field.propertyNames()).containsExactlyInAnyOrder("field", "reason");
    }
  }

  /**
   * A chave de mapa vem do cliente e nunca volta: o campo sai como {@code attrs[]}, e o índice de
   * lista fica. A chave tem um segredo, um número com formato de CPF e mais de 64 caracteres.
   */
  @Test
  void mapKeyNeverComesBackInTheFieldName() throws Exception {
    String secret = HexFormat.of().formatHex(bytes(24));
    String cpf = LogTestData.formattedCpf(LogTestData.cpf());
    String attribute = cpf + "-" + secret + "-" + "k".repeat(40);
    HttpResponse<String> response =
        post(
            "{\"label\": \"ok\", \"attrs\": {\"%s\": \"\", \"plain\": \"x\"},".formatted(attribute)
                + " \"items\": [{\"name\": \"a\"}, {\"name\": \"\"}]}",
            Map.of());

    JsonNode body = refused(response);
    assertThat(fields(body))
        .containsExactlyInAnyOrder("attrs[]:not_blank", "items[1].name:not_blank");
    assertThat(response.body())
        .doesNotContain(secret)
        .doesNotContain(secret.substring(0, 12))
        .doesNotContain(cpf);
  }

  /**
   * Chave com colchetes e ponto, que no caminho padrão do Spring quebra a leitura do valor
   * rejeitado com uma exceção que traz a chave: sai o mesmo 422, sem a chave, e não um 500.
   */
  @Test
  void mapKeyWithBracketsIsRefusedWithoutTheKey() throws Exception {
    String secret = HexFormat.of().formatHex(bytes(16));
    String attribute = "a]" + secret + "[b.c";
    HttpResponse<String> response =
        post("{\"label\": \"ok\", \"attrs\": {\"%s\": \"\"}}".formatted(attribute), Map.of());

    assertThat(fields(refused(response))).containsExactly("attrs[]:not_blank");
    assertThat(response.body()).doesNotContain(secret);
  }

  /** Pela validação de método (restrição no parâmetro de consulta), a chave também não volta. */
  @Test
  void methodValidationRefusalKeepsTheKeyOutToo() throws Exception {
    String secret = HexFormat.of().formatHex(bytes(16));
    String attribute = "a]" + secret + "[b";
    HttpResponse<String> response =
        post(
            "/v1/test/validation/tagged-notes?tag=" + "t".repeat(9),
            "{\"label\": \"\", \"attrs\": {\"%s\": \"\"}}".formatted(attribute),
            Map.of());

    assertThat(fields(refused(response)))
        .containsExactlyInAnyOrder("label:not_blank", "attrs[]:not_blank", "tag:size");
    assertThat(response.body()).doesNotContain(secret);
  }

  /**
   * A validação do corpo roda antes da idempotência: com {@code Idempotency-Key}, o corpo inválido
   * recebe o mesmo 422, sem chegar ao registro (este contexto não tem banco, e a idempotência com a
   * chave falharia fechado com 500).
   */
  @Test
  void invalidBodyWithAnIdempotencyKeyIsRefusedBeforeTheIdempotencyRecord() throws Exception {
    HttpResponse<String> response =
        post("{\"label\": \"\"}", Map.of("Idempotency-Key", HexFormat.of().formatHex(bytes(8))));

    assertThat(fields(refused(response))).containsExactly("label:not_blank");
  }

  private JsonNode refused(HttpResponse<String> response) throws IOException {
    assertThat(response.statusCode()).as(response.body()).isEqualTo(422);
    assertThat(BeanValidationTestController.CALLS).hasValue(0);
    JsonNode body = JSON.readTree(response.body());
    assertThat(body.get("error").get("code").asString()).isEqualTo("validation_failed");
    assertThat(body.get("error").get("message").asString())
        .isEqualTo("Um ou mais campos são inválidos.");
    String requestId = response.headers().firstValue("X-Request-Id").orElseThrow();
    assertThat(body.get("request_id").asString()).isEqualTo(requestId);
    assertThat(body.propertyNames()).containsExactlyInAnyOrder("error", "request_id");
    return body;
  }

  private static List<String> fields(JsonNode body) {
    return body.get("error")
        .get("fields")
        .valueStream()
        .map(field -> field.get("field").asString() + ":" + field.get("reason").asString())
        .toList();
  }

  private HttpResponse<String> post(String json, Map<String, String> headers) throws Exception {
    return post(NOTES, json, headers);
  }

  private HttpResponse<String> post(String path, String json, Map<String, String> headers)
      throws Exception {
    HttpRequest.Builder request =
        HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
            .header("Authorization", ApiProbe.VALID)
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(json));
    headers.forEach(request::header);
    return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
  }

  private static byte[] bytes(int length) {
    byte[] bytes = new byte[length];
    RANDOM.nextBytes(bytes);
    return bytes;
  }
}
