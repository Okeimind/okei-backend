package io.github.okeimind.api.validation;

import static org.assertj.core.api.Assertions.assertThat;

import archfixtures.fieldreasons.api.OwnRule;
import io.github.okeimind.api.ApiProbe;
import io.github.okeimind.api.ApiRole;
import io.github.okeimind.api.error.OwnReason;
import io.github.okeimind.ops.CapturedLogs;
import io.github.okeimind.ops.logging.LogTestData;
import io.github.okeimind.shared.TestEnvironments;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Bean Validation pela {@code /v1} real: o provedor está no classpath, e o DTO com {@code NotBlank}
 * recebido por {@code @Valid} recusa o corpo inválido com 422 {@code validation_failed}, o motivo
 * do contrato e o {@code request_id}, sem devolver nenhum valor enviado e sem chamar o método do
 * controller. Sem o provedor, a restrição seria ignorada e o corpo inválido passaria.
 */
@SpringBootTest(
    webEnvironment = WebEnvironment.RANDOM_PORT,
    properties = {TestEnvironments.OUTSIDE_LOCAL_MODE, TestEnvironments.LOOPBACK_ONLY})
@Import({
  ApiProbe.class,
  BeanValidationTestController.class,
  BeanValidationContextTest.AgreementReason.class
})
@ApiRole
class BeanValidationContextTest {

  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final String NOTES = "/v1/test/validation/notes";
  private static final String CONTACTS = "/v1/test/validation/contacts";
  private static final String WIDE = "/v1/test/validation/wide";
  private static final String WIDE_BETWEEN = "/v1/test/validation/wide-between";
  private static final SecureRandom RANDOM = new SecureRandom();

  /** Motivo próprio de uma restrição de teste, declarado como o módulo dono o declara. */
  @TestConfiguration(proxyBeanMethods = false)
  static class AgreementReason {

    @Bean
    OwnReason agreementRefused() {
      return OwnReason.of(OwnRule.class, "test_agreement_refused");
    }
  }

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
  void blankFieldIsRefusedAsRequiredWithTheRequestId() throws Exception {
    HttpResponse<String> response = post("{\"label\": \" \\t \"}", Map.of());

    JsonNode body = refused(response);
    assertThat(fields(body)).containsExactly("label:required");
  }

  @Test
  void missingFieldIsRefusedAsRequired() throws Exception {
    HttpResponse<String> response = post("{}", Map.of());

    assertThat(fields(refused(response))).containsExactly("label:required");
  }

  @Test
  void refusalListsEveryInvalidFieldAndEchoesNoValue() throws Exception {
    String canary = "c" + HexFormat.of().formatHex(bytes(16));
    HttpResponse<String> response =
        post("{\"label\": \"\", \"note\": \"%s\"}".formatted(canary), Map.of());

    JsonNode body = refused(response);
    assertThat(fields(body)).containsExactlyInAnyOrder("label:required", "note:too_long");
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
        .containsExactlyInAnyOrder("attrs[]:required", "items[1].name:required");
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

    assertThat(fields(refused(response))).containsExactly("attrs[]:required");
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
        .containsExactlyInAnyOrder("label:required", "attrs[]:required", "tag:too_long");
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

    assertThat(fields(refused(response))).containsExactly("label:required");
  }

  // Nome, motivo e ordem do contrato

  @Test
  void renamedFieldsComeBackWithTheNameOfTheJson() throws Exception {
    String body =
        """
        {"display_name": "", "code": "abc", "amount": 1, "address": {"postal_code": " "},
         "items": [{"unit_name": "a", "label": "abc"}, {"unit_name": "", "label": "abc"}]}
        """;

    assertThat(fields(refused(post(CONTACTS, body, Map.of()))))
        .containsExactly(
            "display_name:required", "address.postal_code:required", "items[1].unit_name:required");
  }

  /** O corpo traz os campos na ordem inversa da declaração; a resposta segue a declaração. */
  @Test
  void refusalsFollowTheOrderOfTheSchemaAndNotTheOrderOfTheBody() throws Exception {
    String body =
        """
        {"agreement": "x", "balance": 123.45,
         "items": [{"label": "ab", "unit_name": ""}, {"label": "abc", "unit_name": " "}],
         "amount": 0, "address": {"postal_code": ""}, "code": "ABCDE", "display_name": " "}
        """;

    assertThat(fields(refused(post(CONTACTS, body, Map.of()))))
        .containsExactly(
            "display_name:required",
            "code:too_long",
            "address.postal_code:required",
            "amount:out_of_range",
            "items[0].unit_name:required",
            "items[0].label:too_short",
            "items[1].unit_name:required",
            "balance:invalid_format",
            "agreement:test_agreement_refused");
  }

  /** Restrição fora da tabela: o motivo comum de formato, sem o nome dela na resposta. */
  @Test
  void constraintOutsideTheTableIsAnInvalidFormat() throws Exception {
    HttpResponse<String> response =
        post(CONTACTS, "{\"display_name\": \"a\", \"amount\": 1, \"balance\": 123.45}", Map.of());

    assertThat(fields(refused(response))).containsExactly("balance:invalid_format");
    assertThat(response.body()).doesNotContainIgnoringCase("digits").doesNotContain("123.45");
  }

  @Test
  void emptyTextIsRequiredAndShortTextIsTooShort() throws Exception {
    String body =
        """
        {"display_name": "a", "amount": 1,
         "items": [{"unit_name": "a", "label": ""}, {"unit_name": "a", "label": "ab"}]}
        """;

    assertThat(fields(refused(post(CONTACTS, body, Map.of()))))
        .containsExactly("items[0].label:required", "items[1].label:too_short");
  }

  @Test
  void theFirstTwentyOfTheSchemaStayWhenThereAreMore() throws Exception {
    JsonNode error = refused(post(WIDE, wideBody(25), Map.of())).get("error");

    assertThat(items(error)).containsExactlyElementsOf(wide(25, 20));
    assertThat(error.get("fields_truncated").asBoolean()).isTrue();
  }

  @Test
  void parametersComeBeforeTheBodyInTheOrderOfTheirDeclaration() throws Exception {
    JsonNode error =
        refused(post(WIDE_BETWEEN + "?after=long&until=long", wideBody(3), Map.of())).get("error");

    assertThat(items(error))
        .containsExactly(
            "until:too_long", "after:too_long", "w25:required", "w24:required", "w23:required");
    assertThat(error.has("fields_truncated")).isFalse();
  }

  @Test
  void theCutCountsTheParametersAndTheBodyTogether() throws Exception {
    JsonNode error =
        refused(post(WIDE_BETWEEN + "?after=long&until=long", wideBody(19), Map.of())).get("error");

    List<String> expected = new ArrayList<>(List.of("until:too_long", "after:too_long"));
    expected.addAll(wide(25, 18));
    assertThat(items(error)).containsExactlyElementsOf(expected);
    assertThat(error.get("fields_truncated").asBoolean()).isTrue();
  }

  /** A leitura estrita recusa antes da validação, e as duas listas não se misturam. */
  @Test
  void unknownFieldIsRefusedAloneBeforeTheFieldRules() throws Exception {
    JsonNode body = refused(post("{\"label\": \"\", \"other\": 1}", Map.of()));

    assertThat(fields(body)).containsExactly("other:unknown_field");
  }

  /**
   * O Spring recusa o parâmetro ausente ou de tipo errado ao ler os argumentos, antes de validar, e
   * para no primeiro: ele sai sozinho, sem o outro parâmetro nem os itens do corpo.
   */
  @Test
  void firstMissingOrMistypedParameterIsRefusedAlone() throws Exception {
    String counted = "/v1/test/validation/counted-before";

    // Ausente, com o corpo inválido.
    assertThat(fields(refused(post(WIDE_BETWEEN + "?until=ok", wideBody(3), Map.of()))))
        .containsExactly("after:required");
    assertThat(fields(refused(post(counted + "?count=1", "{}", Map.of()))))
        .containsExactly("size:required");
    // Dois na mesma situação: só o primeiro da declaração.
    assertThat(fields(refused(post(WIDE_BETWEEN, wideBody(3), Map.of()))))
        .containsExactly("until:required");
    assertThat(fields(refused(post(counted, "{}", Map.of())))).containsExactly("count:required");
    assertThat(fields(refused(post(counted + "?size=x", "{}", Map.of()))))
        .containsExactly("count:required");
    assertThat(fields(refused(post(counted + "?count=x", "{}", Map.of()))))
        .containsExactly("count:invalid_format");
    assertThat(fields(refused(post(counted + "?size=x&count=x", "{}", Map.of()))))
        .containsExactly("count:invalid_format");
    // Ausente, com um corpo que a leitura estrita recusaria.
    assertThat(fields(refused(post(WIDE_BETWEEN, "{\"other\": 1}", Map.of()))))
        .containsExactly("until:required");
    // Ausente junto de outro presente e fora da regra.
    assertThat(fields(refused(post(WIDE_BETWEEN + "?until=long", wideBody(3), Map.of()))))
        .containsExactly("after:required");
  }

  /** Na leitura do corpo, a chave de mapa também não volta, nem vai ao log. */
  @Test
  void mapKeyOfAnUnreadableValueStaysOutOfTheResponseAndOfTheLog() throws Exception {
    String key = "k" + LogTestData.letters(16);
    try (CapturedLogs logs = CapturedLogs.start()) {
      HttpResponse<String> response =
          post(
              "/v1/test/validation/palettes",
              "{\"colors\": {\"%s\": \"GREEN\"}}".formatted(key),
              Map.of());

      assertThat(fields(refused(response))).containsExactly("colors[]:invalid_format");
      assertThat(response.body()).doesNotContain(key);
      assertThat(String.join("", logs.lines())).doesNotContain(key);
    }
  }

  // Restrição no valor de retorno

  /**
   * O valor devolvido fora da regra é falha do servidor: 500 sem campo e sem nome interno, e uma
   * linha no log com a operação e o tipo da falha. O parâmetro do mesmo método continua 422.
   */
  @Test
  void returnValueOutsideItsOwnRuleIsAServerError() throws Exception {
    String path = "/v1/test/validation/broken-returns/";
    assertThat(get(path + 1).statusCode()).isEqualTo(200);

    try (CapturedLogs logs = CapturedLogs.start()) {
      HttpResponse<String> response = get(path + 2);

      assertThat(response.statusCode()).as(response.body()).isEqualTo(500);
      JsonNode error = JSON.readTree(response.body()).get("error");
      assertThat(error.get("code").asString()).isEqualTo("internal_error");
      assertThat(error.get("fields")).isEmpty();
      assertThat(response.body())
          .doesNotContainIgnoringCase("size", "return", "string", "validat", "body")
          .doesNotContain(BeanValidationTestController.RETURNED);

      List<String> errors =
          logs.lines().stream().filter(line -> line.contains("\"ERROR\"")).toList();
      assertThat(errors).hasSize(1);
      assertThat(errors.getFirst())
          .contains("GET /v1/test/validation/broken-returns/{size}")
          .contains("HandlerMethodValidationException")
          .doesNotContain(
              BeanValidationTestController.RETURNED,
              "brokenReturn",
              "BeanValidationTest",
              "Size",
              "error_stack");
    }

    BeanValidationTestController.CALLS.set(0);
    assertThat(fields(refused(get(path + 100)))).containsExactly("size:out_of_range");
  }

  /** Itens de {@code count} campos a partir do {@code w<first>}, na ordem da declaração. */
  private static List<String> wide(int first, int count) {
    return IntStream.range(0, count)
        .mapToObj(index -> "w%02d:required".formatted(first - index))
        .toList();
  }

  /** Corpo com os {@code invalid} primeiros campos em branco e os outros válidos. */
  private static String wideBody(int invalid) {
    return IntStream.rangeClosed(1, 25)
        .mapToObj(number -> "\"w%02d\": \"%s\"".formatted(number, number > 25 - invalid ? "" : "x"))
        .collect(Collectors.joining(", ", "{", "}"));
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
    return items(body.get("error"));
  }

  private static List<String> items(JsonNode error) {
    return error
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

  private HttpResponse<String> get(String path) throws Exception {
    return client.send(
        HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
            .header("Authorization", ApiProbe.VALID)
            .build(),
        HttpResponse.BodyHandlers.ofString());
  }

  private static byte[] bytes(int length) {
    byte[] bytes = new byte[length];
    RANDOM.nextBytes(bytes);
    return bytes;
  }
}
