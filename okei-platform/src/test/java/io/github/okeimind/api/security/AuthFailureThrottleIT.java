package io.github.okeimind.api.security;

import static io.github.okeimind.api.security.ApiFixtures.bearer;
import static io.github.okeimind.api.security.ApiHttp.bodyWithoutRequestId;
import static io.github.okeimind.api.security.ApiHttp.headersWithoutRequestId;
import static io.github.okeimind.api.security.ApiHttp.json;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.api.ratelimit.RateLimitHeaders;
import io.github.okeimind.api.security.RateLimitIT.RemoteAddressFromTheTest;
import io.github.okeimind.db.CredentialFixtures.Credential;
import io.github.okeimind.iam.GeneratedApiKey;
import io.github.okeimind.iam.internal.SecureApiKeyGenerator;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Import;

/**
 * Limite das falhas de autenticação pela cadeia real, com o banco e o relógio simulado: 30 por
 * minuto por endereço e 30 por {@code key_id} apresentado, exista a credencial ou não; a falha a
 * mais recebe 429 com {@code Retry-After} no lugar do 401, com a mesma resposta nos dois casos; e a
 * credencial correta nunca é recusada, nem do endereço nem com o {@code key_id} esgotados.
 */
@Import(RemoteAddressFromTheTest.class)
class AuthFailureThrottleIT extends ApiTestBase {

  private static final SecureApiKeyGenerator KEYS = new SecureApiKeyGenerator();
  private static final String PATH = "/v1/test/baits";
  private static final int PER_MINUTE = 30;
  private static final String ATTACKER = "203.0.113.7";

  /**
   * O balde local guarda o gasto do teste anterior e decide se o banco passar do prazo: um minuto
   * depois, ele está cheio.
   */
  @BeforeEach
  void refillTheLocalBuckets() {
    clock.advance(Duration.ofMinutes(1));
  }

  @Test
  void thirtyFirstFailureOfAnAddressIsA429() {
    for (int i = 0; i < PER_MINUTE; i++) {
      assertThat(get(ATTACKER, invented()).statusCode()).as("failure %d", i + 1).isEqualTo(401);
    }

    assertRefused(get(ATTACKER, invented()));
    assertRefused(get(ATTACKER, null));
    assertRefused(get(ATTACKER, "Bearer not-a-key"));
    assertThat(get("198.51.100.9", invented()).statusCode()).isEqualTo(401);

    clock.advance(Duration.ofSeconds(2));
    assertThat(get(ATTACKER, invented()).statusCode()).isEqualTo(401);
    assertRefused(get(ATTACKER, invented()));
  }

  /** Trocar de endereço não livra quem tenta sempre a mesma credencial. */
  @Test
  void thirtyFirstFailureOfAKeyIdIsTheSame429ForAnExistingAndANonexistentOne() {
    Credential existing = f.x1Key;
    GeneratedApiKey nonexistent = KEYS.generate("production");
    HttpResponse<String> reference401 = get("192.0.2.1", null);

    HttpResponse<String> refusedExisting = exhaustKeyId(existing.keyId(), reference401, "192.0.2.");
    HttpResponse<String> refusedNonexistent =
        exhaustKeyId(nonexistent.keyId(), reference401, "198.51.100.");

    assertRefused(refusedExisting);
    assertRefused(refusedNonexistent);
    assertThat(bodyWithoutRequestId(refusedExisting))
        .isEqualTo(bodyWithoutRequestId(refusedNonexistent));
    assertThat(headersWithoutRequestId(refusedExisting))
        .isEqualTo(headersWithoutRequestId(refusedNonexistent));
  }

  @Test
  void correctCredentialIsNeverRefusedByTheFailureBuckets() {
    for (int i = 0; i < PER_MINUTE * 2; i++) {
      get(ATTACKER, wrongSecret(f.x1Key.keyId()));
    }
    assertRefused(get(ATTACKER, wrongSecret(f.x1Key.keyId())));

    for (int i = 0; i < 100; i++) {
      HttpResponse<String> accepted = get(ATTACKER, bearer(f.x1Key));
      assertThat(accepted.statusCode()).as("request %d", i + 1).isEqualTo(200);
      assertThat(accepted.headers().firstValue(RateLimitHeaders.REMAINING))
          .contains(Integer.toString(99 - i));
    }
    // O 429 seguinte é o do balde da credencial, com os cabeçalhos dela.
    HttpResponse<String> ownLimit = get(ATTACKER, bearer(f.x1Key));
    assertThat(ownLimit.statusCode()).isEqualTo(429);
    assertThat(ownLimit.headers().firstValue(RateLimitHeaders.LIMIT)).contains("600");
  }

  /** Requisições com a credencial correta não gastam dos baldes das falhas. */
  @Test
  void successesDoNotConsumeFromTheFailureBuckets() {
    for (int i = 0; i < PER_MINUTE * 2; i++) {
      assertThat(get(ATTACKER, bearer(f.x1Key)).statusCode()).isEqualTo(200);
    }

    assertThat(get(ATTACKER, wrongSecret(f.x1Key.keyId())).statusCode()).isEqualTo(401);
  }

  /** A credencial vencida, a revogada e a do outro ambiente também contam. */
  @Test
  void everyKindOfFailureConsumes() {
    List<String> kinds =
        List.of(
            bearer(f.x1Expired),
            bearer(f.x1Revoked),
            bearer(f.x1Key).replace("ak_live_", "ak_test_"),
            wrongSecret(f.x1Key.keyId()),
            "Basic abc");
    for (int i = 0; i < PER_MINUTE; i++) {
      assertThat(get(ATTACKER, kinds.get(i % kinds.size())).statusCode()).isEqualTo(401);
    }
    for (String kind : kinds) {
      assertRefused(get(ATTACKER, kind));
    }
  }

  /** O 429 só sai depois de o autenticador rodar inteiro, comparação incluída. */
  @Test
  void refusedFailureStillRunsTheAuthentication() {
    for (int i = 0; i < PER_MINUTE; i++) {
      get(ATTACKER, invented());
    }
    int calls = counting().calls();

    assertRefused(get(ATTACKER, invented()));

    assertThat(counting().calls()).isEqualTo(calls + 1);
  }

  private HttpResponse<String> exhaustKeyId(
      String keyId, HttpResponse<String> reference401, String network) {
    for (int i = 0; i < PER_MINUTE; i++) {
      HttpResponse<String> failure = get(network + (i + 10), wrongSecret(keyId));
      assertThat(failure.statusCode()).as("failure %d", i + 1).isEqualTo(401);
      assertThat(bodyWithoutRequestId(failure)).isEqualTo(bodyWithoutRequestId(reference401));
      assertThat(headersWithoutRequestId(failure)).isEqualTo(headersWithoutRequestId(reference401));
    }
    return get(network + "100", wrongSecret(keyId));
  }

  private HttpResponse<String> get(String address, @Nullable String authorization) {
    Map<String, String> headers = new TreeMap<>();
    headers.put(RemoteAddressFromTheTest.HEADER, address);
    if (authorization != null) {
      headers.put("Authorization", authorization);
    }
    return http.send("GET", PATH, headers, null);
  }

  private static void assertRefused(HttpResponse<String> response) {
    assertThat(response.statusCode()).isEqualTo(429);
    assertThat(response.headers().firstValue("Retry-After")).contains("2");
    assertThat(json(response).path("error").path("code").asString()).isEqualTo("rate_limited");
    assertThat(json(response).path("request_id").asString())
        .isEqualTo(response.headers().firstValue("X-Request-Id").orElseThrow());
    assertThat(response.headers().firstValue("WWW-Authenticate")).isEmpty();
    assertThat(response.headers().firstValue(RateLimitHeaders.LIMIT)).isEmpty();
    assertThat(response.headers().firstValue(RateLimitHeaders.REMAINING)).isEmpty();
    assertThat(response.headers().firstValue(RateLimitHeaders.RESET)).isEmpty();
  }

  /** Uma chave no formato, que nunca foi emitida. */
  static String invented() {
    return "Bearer " + KEYS.generate("production").key().reveal();
  }

  /** O {@code key_id} dado com o segredo de outra chave. */
  static String wrongSecret(String keyId) {
    String other = KEYS.generate("production").key().reveal();
    return "Bearer ak_live_" + keyId + other.substring(other.indexOf('.'));
  }
}
