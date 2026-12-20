package io.github.okeimind.idempotency.internal;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.idempotency.IdempotencyKey;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/**
 * Hash do pedido e chave da trava: a forma canônica ignora a ordem dos campos e os espaços, e
 * qualquer diferença de método, rota, variável de caminho, consulta ou corpo muda o hash.
 */
class RequestFingerprintTest {

  private static final String ROUTE = "/v1/test/{id}/cancel";

  @Test
  void fieldOrderAndWhitespaceDoNotChangeTheHash() {
    assertThat(body("{\"a\":1,\"b\":{\"y\":[1,2],\"x\":\"t\"}}"))
        .isEqualTo(body(" {\n  \"b\" : { \"x\" : \"t\", \"y\" : [ 1 , 2 ] },\t\"a\" : 1 }"));
    assertThat(
            RequestFingerprint.canonical(
                tools.jackson.databind.json.JsonMapper.builder()
                    .build()
                    .readTree("{ \"b\": 2, \"a\": [ {\"d\": 1, \"c\": 0} ] }")))
        .isEqualTo("{\"a\":[{\"c\":0,\"d\":1}],\"b\":2}");
  }

  @Test
  void anyDifferenceInTheBodyChangesTheHash() {
    byte[] base = body("{\"a\":1}");
    assertThat(body("{\"a\":2}")).isNotEqualTo(base);
    assertThat(body("{\"a\":1,\"b\":null}")).isNotEqualTo(base);
    assertThat(body("{\"a\":\"1\"}")).isNotEqualTo(base);
    assertThat(body("{\"a\":1.0}")).isNotEqualTo(base);
    assertThat(body("[{\"a\":1}]")).isNotEqualTo(base);
    assertThat(body("{\"a\":[1,2]}")).isNotEqualTo(body("{\"a\":[2,1]}"));
  }

  @Test
  void absentAndEmptyBodiesAreTheSameAndDifferFromAnEmptyObject() {
    assertThat(body(null)).isEqualTo(body(""));
    assertThat(body("{}")).isNotEqualTo(body(null));
  }

  @Test
  void bodyThatIsNotJsonEntersAsItCame() {
    assertThat(body("não é json")).isNotEqualTo(body("não é  json"));
  }

  @Test
  void methodRouteAndPathVariablesEnterTheHash() {
    byte[] base = hash("POST", ROUTE, Map.of("id", "a"), null, null);
    assertThat(hash("PUT", ROUTE, Map.of("id", "a"), null, null)).isNotEqualTo(base);
    assertThat(hash("POST", "/v1/test/{id}/other", Map.of("id", "a"), null, null))
        .isNotEqualTo(base);
    assertThat(hash("POST", ROUTE, Map.of("id", "b"), null, null)).isNotEqualTo(base);
    assertThat(hash("POST", ROUTE, Map.of("id", "a"), null, null)).isEqualTo(base);
  }

  @Test
  void queryIsDecodedAndOrderedButEveryValueCounts() {
    byte[] ordered = hash("POST", ROUTE, Map.of(), "a=1&b=2", null);
    assertThat(hash("POST", ROUTE, Map.of(), "b=2&a=1", null)).isEqualTo(ordered);
    assertThat(hash("POST", ROUTE, Map.of(), "b=%32&a=1", null)).isEqualTo(ordered);
    assertThat(hash("POST", ROUTE, Map.of(), "a=1&b=3", null)).isNotEqualTo(ordered);
    assertThat(hash("POST", ROUTE, Map.of(), "a=1&b=2&b=2", null)).isNotEqualTo(ordered);
    assertThat(hash("POST", ROUTE, Map.of(), null, null)).isNotEqualTo(ordered);
    assertThat(RequestFingerprint.queryPairs("x=%ZZ&&y")).hasSize(2);
  }

  @Test
  void partsDoNotRunIntoEachOther() {
    assertThat(hash("POST", ROUTE, Map.of("ab", "c"), null, null))
        .isNotEqualTo(hash("POST", ROUTE, Map.of("a", "bc"), null, null));
  }

  @Test
  void lockKeyCoversEveryPartOfTheRecordKey() {
    Sha256LockKeyDerivation derivation = new Sha256LockKeyDerivation();
    UUID owner = UUID.randomUUID();
    RecordKey base = key("production", "account", owner, ROUTE, "k");
    long expected = derivation.derive(base);
    assertThat(derivation.derive(key("production", "account", owner, ROUTE, "k")))
        .isEqualTo(expected);
    assertThat(
            List.of(
                derivation.derive(key("sandbox", "account", owner, ROUTE, "k")),
                derivation.derive(key("production", "organization", owner, ROUTE, "k")),
                derivation.derive(key("production", "account", UUID.randomUUID(), ROUTE, "k")),
                derivation.derive(key("production", "account", owner, "/v1/other", "k")),
                derivation.derive(key("production", "account", owner, ROUTE, "k2"))))
        .doesNotContain(expected);
  }

  private static RecordKey key(
      String environment, String ownerType, UUID owner, String route, String value) {
    return new RecordKey(
        environment,
        new RecordKey.Owner(ownerType, owner),
        "POST",
        route,
        IdempotencyKey.parse(List.of(value)));
  }

  private static byte[] body(@Nullable String json) {
    return hash(
        "POST", ROUTE, Map.of(), null, json == null ? null : json.getBytes(StandardCharsets.UTF_8));
  }

  private static byte[] hash(
      String method,
      String route,
      Map<String, String> variables,
      @Nullable String query,
      byte @Nullable [] body) {
    return RequestFingerprint.sha256(method, route, variables, query, body);
  }
}
