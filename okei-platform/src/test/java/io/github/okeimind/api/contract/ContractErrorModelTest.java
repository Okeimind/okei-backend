package io.github.okeimind.api.contract;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.api.ApiProbe;
import io.github.okeimind.api.ApiRole;
import io.github.okeimind.api.RawHttp;
import io.github.okeimind.api.RawHttp.Body;
import io.github.okeimind.api.RawHttp.Response;
import io.github.okeimind.api.RequestBodyLimitFilterOff;
import io.github.okeimind.shared.TestEnvironments;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.NestedTestConfiguration;
import org.springframework.test.context.NestedTestConfiguration.EnclosingConfiguration;
import tools.jackson.databind.node.ObjectNode;

/**
 * Modelo de erro contra o contrato. (a) Cada resposta de erro de um conjunto fixo de sondas pelo
 * servidor real valida contra o esquema {@code Error} do contrato, com o validador de JSON Schema
 * 2020-12 em mundo fechado, e o código dela está no catálogo com o status. (b) Todo código que o
 * código de produção declara está no catálogo, e todo código do catálogo existe no código ou na
 * reserva, com iscas nos dois sentidos.
 */
@SpringBootTest(
    webEnvironment = WebEnvironment.RANDOM_PORT,
    properties = {TestEnvironments.OUTSIDE_LOCAL_MODE, TestEnvironments.LOOPBACK_ONLY})
@Import(ApiProbe.class)
@ApiRole
class ContractErrorModelTest {

  private static final String JSON = "Content-Type: application/json";

  private final OpenApiContract contract = OpenApiContract.load();

  @LocalServerPort private int port;

  private RawHttp http;

  @BeforeEach
  void setUp() {
    http = new RawHttp(port);
  }

  // (a) Sondas

  @Test
  void everyProbedErrorResponseValidatesAgainstTheErrorSchemaOfTheContract() {
    Map<String, Response> probes = new LinkedHashMap<>();
    probes.put("401", get("/v1/test/probe/number?value=1", null));
    probes.put("403 scope", get("/v1/test/probe/webhooks", ApiProbe.VALID));
    probes.put("404 route", get("/v1/test/probe/missing", ApiProbe.VALID));
    probes.put("404 outside the api", get("/missing", null));
    probes.put("405", send("PUT /v1/test/probe/number", ApiProbe.VALID, JSON, "{}"));
    probes.put(
        "413 filter",
        http.exchange(
            head("POST /v1/test/probe/drafts", ApiProbe.VALID, JSON, 262_145), Body.none()));
    probes.put(
        "415",
        send("POST /v1/test/probe/drafts", ApiProbe.VALID, "Content-Type: text/plain", "{}"));
    probes.put(
        "400 malformed json", send("POST /v1/test/probe/drafts", ApiProbe.VALID, JSON, "{x"));
    probes.put("422 parameter type", get("/v1/test/probe/number?value=ten", ApiProbe.VALID));
    probes.put(
        "422 fraction in an integer",
        send("POST /v1/test/probe/drafts", ApiProbe.VALID, JSON, "{\"count\": 1.5}"));
    probes.put(
        "422 truncated", send("POST /v1/test/probe/drafts", ApiProbe.VALID, JSON, unknown(21)));
    probes.put(
        "422 account_id",
        get("/v1/test/probe/number?value=1&account_id=not-an-id", ApiProbe.VALID));
    probes.put("503 with Retry-After", get("/v1/test/probe/busy", ApiProbe.VALID));
    probes.put("500", get("/v1/test/probe/boom", ApiProbe.VALID));
    probes.put("400 refused by the container", raw("GET /v1/test HTTP/1.1\r\nX-Id: a\u001bb"));
    probes.put("404 error path called directly", get("/error", null));

    Map<String, Integer> statuses = new LinkedHashMap<>();
    probes.forEach((name, response) -> {
      statuses.put(name, response.status());
      assertThat(ContractResponses.errorProblems(contract, response.body()))
          .as(name + " " + response.body())
          .isEmpty();
      String code = response.json().get("error").get("code").asString();
      assertThat(ErrorCatalog.has(contract, response.status(), code))
          .as(name + ": " + response.status() + " " + code + " in the catalog")
          .isTrue();
      assertThat(response.json().get("request_id").asString())
          .as(name)
          .isEqualTo(response.header("X-Request-Id"));
    });
    statuses.forEach((name, status) ->
        assertThat(String.valueOf(status)).as(name).isEqualTo(name.substring(0, 3)));
    assertThat(probes.get("405").header("Allow")).isNotBlank();
    assertThat(probes.get("503 with Retry-After").header("Retry-After")).isEqualTo("1");
    assertThat(probes.get("422 truncated").json().get("error").get("fields_truncated").asBoolean())
        .isTrue();
  }

  @Test
  void responseOutsideTheErrorSchemaFails() {
    String extra =
        "{\"error\": {\"code\": \"not_found\", \"message\": \"m\", \"fields\": [], \"detail\": \"x\"},"
            + " \"request_id\": \"r\"}";
    String tooMany =
        "{\"error\": {\"code\": \"validation_failed\", \"message\": \"m\", \"fields\": ["
            + "{\"field\": \"a\", \"reason\": \"b\"},".repeat(20)
            + "{\"field\": \"a\", \"reason\": \"b\"}], \"fields_truncated\": true},"
            + " \"request_id\": \"r\"}";
    String falseFlag =
        "{\"error\": {\"code\": \"bad_request\", \"message\": \"m\", \"fields\": [],"
            + " \"fields_truncated\": false}, \"request_id\": \"r\"}";

    assertThat(ContractResponses.errorProblems(contract, extra)).isNotEmpty();
    assertThat(ContractResponses.errorProblems(contract, tooMany)).isNotEmpty();
    assertThat(ContractResponses.errorProblems(contract, falseFlag)).isNotEmpty();
  }

  // (b) Catálogo nos dois sentidos

  @Test
  void everyCodeOfTheCodeIsInTheCatalogAndEveryCatalogEntryExists() {
    Set<String> declared = ErrorCatalog.declaredCodes();

    assertThat(declared)
        .contains(
            "validation_failed",
            "internal_error",
            "payload_too_large",
            "invalid_state_transition",
            "not_found",
            "rate_limited");
    assertThat(ErrorCatalog.problems(contract, declared)).isEmpty();
  }

  @Test
  void newCodeInTheCodeWithoutACatalogEntryFails() {
    Set<String> declared = new TreeSet<>(ErrorCatalog.declaredCodes());
    declared.addAll(ErrorCatalog.declaredCodes(location -> true, "contractbaits.errors"));

    assertThat(declared).contains("uncatalogued_bait");
    assertThat(ErrorCatalog.problems(contract, declared))
        .containsExactly("code without a catalog entry: uncatalogued_bait");
  }

  @Test
  void catalogEntryWithoutCodeOrReservedCodeThatExistsFails() {
    OpenApiContract orphan = contract.copy();
    ((tools.jackson.databind.node.ArrayNode)
            orphan.root().at("/components/schemas/Error/x-error-codes"))
        .addObject()
        .put("status", 409)
        .put("code", "orphan_code")
        .put("description", "Sem código.");
    OpenApiContract reserved = contract.copy();
    for (var entry : reserved.root().at("/components/schemas/Error/x-error-codes")) {
      if (entry.path("code").asString("").equals("payload_too_large")) {
        ((ObjectNode) entry).put("reserved", "Ainda não.");
      }
    }

    assertThat(ErrorCatalog.problems(orphan, ErrorCatalog.declaredCodes()))
        .containsExactly("catalog entry without code nor reservation: orphan_code");
    assertThat(ErrorCatalog.problems(reserved, ErrorCatalog.declaredCodes()))
        .contains("reserved catalog entry that the code declares: payload_too_large");
  }

  /** O 413 da segunda barreira, com o filtro do teto desligado só neste contexto. */
  @Nested
  @NestedTestConfiguration(EnclosingConfiguration.OVERRIDE)
  @ApiRole
  @SpringBootTest(
      webEnvironment = WebEnvironment.RANDOM_PORT,
      properties = {TestEnvironments.OUTSIDE_LOCAL_MODE, TestEnvironments.LOOPBACK_ONLY})
  @Import({ApiProbe.class, RequestBodyLimitFilterOff.class})
  class ParserLimit {

    @LocalServerPort private int port;

    @Test
    void theParser413ValidatesAgainstTheErrorSchema() {
      byte[] body =
          ("{\"name\": \"" + "a".repeat(262_144) + "\"}").getBytes(StandardCharsets.UTF_8);
      Response response =
          new RawHttp(port)
              .exchange(
                  head("POST /v1/test/probe/drafts", ApiProbe.VALID, JSON, body.length),
                  Body.of(body));

      assertThat(response.status()).isEqualTo(413);
      assertThat(ContractResponses.errorProblems(contract, response.body())).isEmpty();
      assertThat(response.json().get("error").get("code").asString())
          .isEqualTo("payload_too_large");
    }
  }

  // Apoio

  private Response get(String path, String authorization) {
    return http.exchange(head("GET " + path, authorization, null, 0), Body.none());
  }

  private Response send(String request, String authorization, String contentType, String body) {
    byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
    return http.exchange(head(request, authorization, contentType, bytes.length), Body.of(bytes));
  }

  private Response raw(String head) {
    return http.exchange(head + "\r\nHost: localhost\r\nConnection: close", Body.none());
  }

  private static String head(
      String request, String authorization, String contentType, long length) {
    return request
        + " HTTP/1.1\r\nHost: localhost"
        + (authorization == null ? "" : "\r\nAuthorization: " + authorization)
        + (contentType == null ? "" : "\r\n" + contentType)
        + "\r\nContent-Length: "
        + length;
  }

  private static String unknown(int count) {
    StringBuilder body = new StringBuilder("{");
    for (int index = 0; index < count; index++) {
      body.append(index == 0 ? "" : ", ").append("\"u").append(index).append("\": 0");
    }
    return body.append('}').toString();
  }
}
