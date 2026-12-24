package io.github.okeimind.api.paging;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.api.RawHttp;
import io.github.okeimind.api.paging.MemoryRows.Row;
import io.github.okeimind.api.paging.PagingTestConfiguration.Caller;
import io.github.okeimind.ops.CapturedLogs;
import io.github.okeimind.ops.logging.LogTestData;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;

/**
 * Parâmetros de consulta estritos pelo servidor real, com a query string crua: nome desconhecido,
 * nome com outra caixa, com sufixo, vazio, sem valor, codificado uma e duas vezes, junto de um
 * conhecido; nome com marcação, quebra de linha, controle, unicode ou longo, sem eco; parâmetro de
 * valor único repetido; e nenhum valor recebido na resposta nem no log.
 */
class StrictQueryParametersTest extends PagingHttpTestBase {

  private static final String ITEMS = "/v1/test/paging/items";

  private final String canary = "canario" + UUID.randomUUID().toString().replace("-", "");

  @BeforeEach
  void fillRows() {
    rows.clear();
    Instant at = Instant.parse("2026-12-01T10:00:00Z");
    for (int i = 0; i < 30; i++) {
      rows.insert(new Row(at.plusSeconds(i), UUID.randomUUID(), "r"));
    }
  }

  @Test
  void declaredParametersAreAccepted() {
    RawHttp.Response response = get(Caller.ACCOUNT_A, ITEMS + "?limit=5&external_reference=r");

    assertThat(response.status()).isEqualTo(200);
    assertThat(json(response).path("data")).hasSize(5);
  }

  /** A ordem dos itens é a da declaração da listagem, e não a da consulta. */
  @Test
  void invalidLimitAndFilterAreRefusedTogetherInTheDeclaredOrder() {
    RawHttp.Response response =
        get(Caller.ACCOUNT_A, ITEMS + "?external_reference=" + "r".repeat(256) + "&limit=0");

    assertThat(response.status()).isEqualTo(422);
    JsonNode error = json(response).path("error");
    assertThat(error.path("code").asString()).isEqualTo("validation_failed");
    assertThat(
            error
                .path("fields")
                .valueStream()
                .map(item -> item.path("field").asString() + ":" + item.path("reason").asString()))
        .containsExactly("limit:out_of_range", "external_reference:too_long");
  }

  @Test
  void unknownNameIsRefusedAndNamed() {
    assertUnknown(get(Caller.ACCOUNT_A, ITEMS + "?status=" + canary), "status");
  }

  @Test
  void nameInAnotherCaseIsUnknown() {
    assertUnknown(get(Caller.ACCOUNT_A, ITEMS + "?Limit=5&CURSOR=" + canary), "Limit", "CURSOR");
  }

  @Test
  void nameWithASuffixIsUnknown() {
    assertUnknown(
        get(Caller.ACCOUNT_A, ITEMS + "?limit.x=5&limit%5B%5D=5&limit_=5"),
        "limit.x",
        "limit[]",
        "limit_");
  }

  @Test
  void rawBracketsInTheNameNeverReachTheListing() {
    RawHttp.Response response = get(Caller.ACCOUNT_A, ITEMS + "?limit[]=5");

    assertThat(response.status()).isEqualTo(400);
    assertThat(response.body()).doesNotContain("\"data\"");
  }

  @Test
  void emptyNameIsUnknownWithoutEcho() {
    assertUnknown(get(Caller.ACCOUNT_A, ITEMS + "?=" + canary), "invalid_parameter_name");
  }

  @Test
  void parameterWithoutValueIsUnknown() {
    assertUnknown(get(Caller.ACCOUNT_A, ITEMS + "?status"), "status");
  }

  @Test
  void knownAndUnknownTogetherAreRefusedWithNothingIgnored() {
    RawHttp.Response response =
        get(Caller.ACCOUNT_A, ITEMS + "?limit=5&external_reference=r&extra=" + canary);

    assertUnknown(response, "extra");
    assertThat(response.body()).doesNotContain("\"data\"");
  }

  @Test
  void encodedNameIsDecodedOnceOnly() {
    RawHttp.Response once = get(Caller.ACCOUNT_A, ITEMS + "?%6Cimit=3");
    RawHttp.Response twice = get(Caller.ACCOUNT_A, ITEMS + "?%256Cimit=3");

    assertThat(once.status()).isEqualTo(200);
    assertThat(json(once).path("data")).hasSize(3);
    assertUnknown(twice, "invalid_parameter_name");
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "%3Cscript%3Ealert(1)%3C%2Fscript%3E",
        "a%0Ab",
        "a%0D%0AX-Injected:%201",
        "a%01b",
        "a%7Fb",
        "%C3%A9",
        "limit%E2%80%8B",
        "a%20b",
        "a%22b",
        "a%2Fb",
        "%ZZ",
        "%C3"
      })
  void nameOutsideTheAllowedAlphabetIsNotEchoed(String name) {
    RawHttp.Response response = get(Caller.ACCOUNT_A, ITEMS + "?" + name + "=1");

    assertUnknown(response, "invalid_parameter_name");
    assertThat(response.body()).doesNotContain("script", "X-Injected", "\\n", "\\u0001", "é");
    assertThat(response.headers()).doesNotContainKey("x-injected");
  }

  @Test
  void nameOfSixtyFourCharactersIsEchoedAndSixtyFiveIsNot() {
    String sixtyFour = "a".repeat(64);

    assertUnknown(get(Caller.ACCOUNT_A, ITEMS + "?" + sixtyFour + "=1"), sixtyFour);
    assertUnknown(get(Caller.ACCOUNT_A, ITEMS + "?" + sixtyFour + "b=1"), "invalid_parameter_name");
  }

  @Test
  void onlyTheFirstTenUnknownNamesAreListed() {
    String query =
        String.join(
            "&", IntStream.range(0, 15).mapToObj(i -> "unknown" + i + "=" + canary).toList());

    RawHttp.Response response = get(Caller.ACCOUNT_A, ITEMS + "?" + query);

    assertUnknown(
        response, IntStream.range(0, 10).mapToObj(i -> "unknown" + i).toArray(String[]::new));
    assertThat(json(response).path("error").has("fields_truncated")).isFalse();
  }

  @Test
  void repeatedSingleValueParameterIsRefusedWithoutTakingEither() {
    for (String query :
        List.of(
            "limit=1&limit=2",
            "external_reference=a&external_reference=b",
            "external_reference=r&%65xternal_reference=r")) {
      RawHttp.Response response = get(Caller.ACCOUNT_A, ITEMS + "?" + query);
      JsonNode error = json(response).path("error");

      assertThat(response.status()).as(query).isEqualTo(400);
      assertThat(error.path("code").asString()).isEqualTo("bad_request");
      assertThat(error.path("fields").get(0).path("reason").asString())
          .isEqualTo("duplicate_parameter");
      assertThat(response.body()).doesNotContain("\"data\"");
    }
  }

  @Test
  void unknownComesBeforeRepeatedAndRepeatedBeforeInvalidValues() {
    assertUnknown(get(Caller.ACCOUNT_A, ITEMS + "?limit=1&limit=2&x=1&limit=0"), "x");
    RawHttp.Response repeated =
        get(Caller.ACCOUNT_A, ITEMS + "?limit=1&limit=0&external_reference=");

    assertThat(repeated.status()).isEqualTo(400);
    assertThat(json(repeated).path("error").path("code").asString()).isEqualTo("bad_request");
  }

  @Test
  void invalidLimitAndFilterAnswer422NamingTheParameter() {
    RawHttp.Response response =
        get(Caller.ACCOUNT_A, ITEMS + "?limit=101&external_reference=" + "x".repeat(256));
    JsonNode fields = json(response).path("error").path("fields");

    assertThat(response.status()).isEqualTo(422);
    assertThat(json(response).path("error").path("code").asString()).isEqualTo("validation_failed");
    assertThat(fields.get(0).path("field").asString()).isEqualTo("limit");
    assertThat(fields.get(0).path("reason").asString()).isEqualTo("out_of_range");
    assertThat(fields.get(1).path("field").asString()).isEqualTo("external_reference");
    assertThat(fields.get(1).path("reason").asString()).isEqualTo("too_long");
  }

  @Test
  void accountIdIsLeftToTheTargetAccountAuthentication() {
    RawHttp.Response own =
        get(
            Caller.ORGANIZATION_PRODUCTION,
            ITEMS + "?account_id=" + PagingTestConfiguration.ACCOUNT_A);
    RawHttp.Response foreign =
        get(Caller.ORGANIZATION_PRODUCTION, ITEMS + "?account_id=" + UUID.randomUUID());

    assertThat(own.status()).isEqualTo(200);
    assertThat(foreign.status()).isEqualTo(404);
  }

  @Test
  void listingWithoutTheDeclarationFailsAsAServerError() {
    RawHttp.Response response = get(Caller.ACCOUNT_A, "/v1/test/paging/undeclared?limit=5");

    assertThat(response.status()).isEqualTo(500);
    assertThat(response.body()).doesNotContain("\"data\"");
  }

  @Test
  void noReceivedValueReachesTheResponseOrTheLogs() {
    String digits = LogTestData.cpf();
    String cpf = LogTestData.formattedCpf(digits);
    String token = LogTestData.linkToken();
    List<RawHttp.Response> responses = new ArrayList<>();
    List<String> lines;
    try (CapturedLogs captured = CapturedLogs.start()) {
      responses.add(get(Caller.ACCOUNT_A, ITEMS + "?cpf=" + cpf + "&token=" + token));
      responses.add(get(Caller.ACCOUNT_A, ITEMS + "?limit=" + token));
      responses.add(get(Caller.ACCOUNT_A, ITEMS + "?limit=" + cpf));
      responses.add(
          get(
              Caller.ACCOUNT_A,
              ITEMS + "?external_reference=" + token + "&external_reference=" + cpf));
      responses.add(get(Caller.ACCOUNT_A, ITEMS + "?external_reference=" + cpf + "x".repeat(300)));
      responses.add(get(Caller.ACCOUNT_A, ITEMS + "?cursor=" + token));
      responses.add(get(Caller.ACCOUNT_A, ITEMS + "?external_reference=" + cpf));
      lines = captured.lines();
    }

    assertThat(responses)
        .extracting(RawHttp.Response::status)
        .containsExactly(400, 422, 422, 400, 422, 400, 200);
    String logs = String.join("", lines);
    for (String value : List.of(cpf, digits, token, canary)) {
      assertThat(logs).doesNotContain(value);
      for (RawHttp.Response response : responses) {
        assertThat(response.head() + response.body()).doesNotContain(value);
      }
    }
  }

  private static void assertUnknown(RawHttp.Response response, String... names) {
    JsonNode error = json(response).path("error");
    assertThat(response.status()).isEqualTo(400);
    assertThat(error.path("code").asString()).isEqualTo("unknown_parameter");
    List<String> fields = new ArrayList<>();
    for (JsonNode field : error.path("fields")) {
      assertThat(field.path("reason").asString()).isEqualTo("unknown_parameter");
      fields.add(field.path("field").asString());
    }
    assertThat(fields).containsExactly(names);
    assertThat(response.body()).doesNotContain("canario");
  }
}
