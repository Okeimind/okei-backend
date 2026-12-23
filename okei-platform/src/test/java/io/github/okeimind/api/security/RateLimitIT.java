package io.github.okeimind.api.security;

import static io.github.okeimind.api.security.ApiFixtures.bearer;
import static io.github.okeimind.api.security.ApiHttp.json;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.api.ratelimit.RateLimitHeaders;
import io.github.okeimind.db.CredentialFixtures.Credential;
import jakarta.servlet.Filter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.core.Ordered;

/**
 * Limite por credencial pela cadeia real, contra o banco com as migrações, com o relógio simulado e
 * sem espera: 100 fichas de rajada, uma ficha a cada 100 ms e o balde cheio depois de 10 s; toda
 * requisição autenticada e autorizada consome uma ficha, inclusive a que termina em 4xx, em 5xx ou
 * com a transação desfeita, e a recusada não consome outra; o 429 traz {@code rate_limited}, o
 * {@code request_id} e o {@code Retry-After}; toda resposta que passou pelo limitador traz os
 * cabeçalhos de limite restante, coerentes com o balde; o balde de uma credencial não afeta outra
 * credencial nem o outro ambiente; e trocar o endereço de origem e o {@code X-Forwarded-For} a cada
 * requisição não livra a credencial.
 */
@Import(RateLimitIT.RemoteAddressFromTheTest.class)
class RateLimitIT extends ApiTestBase {

  private static final String BAITS = "/v1/test/baits";
  private static final int BURST = 100;

  @Test
  void burstThenOneTokenEveryHundredMillisecondsThenFullAfterTenSeconds() {
    String key = bearer(f.x1Key);
    for (int i = 0; i < BURST; i++) {
      HttpResponse<String> response = http.get(BAITS, key);
      assertThat(response.statusCode()).as("request %d", i + 1).isEqualTo(200);
      assertQuota(response, BURST - 1 - i);
    }

    HttpResponse<String> refused = http.get(BAITS, key);
    assertRateLimited(refused, "1");
    assertThat(refused.headers().firstValue(RateLimitHeaders.RESET)).contains("1");
    assertRateLimited(http.get(BAITS, key), "1");

    clock.advance(Duration.ofMillis(100));
    HttpResponse<String> oneToken = http.get(BAITS, key);
    assertThat(oneToken.statusCode()).isEqualTo(200);
    assertQuota(oneToken, 0);
    assertRateLimited(http.get(BAITS, key), "1");

    clock.advance(Duration.ofSeconds(10));
    for (int i = 0; i < BURST; i++) {
      assertThat(http.get(BAITS, key).statusCode()).as("after the refill %d", i + 1).isEqualTo(200);
    }
    assertRateLimited(http.get(BAITS, key), "1");
  }

  /** O 429 não consome ficha: depois de várias recusas, 100 ms devolvem exatamente uma ficha. */
  @Test
  void refusedRequestsDoNotConsumeAnotherToken() {
    String key = bearer(f.x1Key);
    exhaust(f.x1Key);
    for (int i = 0; i < 20; i++) {
      assertRateLimited(http.get(BAITS, key), "1");
    }

    clock.advance(Duration.ofMillis(100));

    assertThat(http.get(BAITS, key).statusCode()).isEqualTo(200);
    assertRateLimited(http.get(BAITS, key), "1");
  }

  @Test
  void everyAuthenticatedAndAuthorizedRequestConsumesATokenWhateverTheOutcome() throws Exception {
    String key = bearer(f.x1Key);
    Map<String, Integer> expected = new LinkedHashMap<>();
    List<HttpResponse<String>> responses = new ArrayList<>();
    for (int i = 0; i < BURST / 5; i++) {
      responses.add(http.get(BAITS, key));
      responses.add(http.get("/v1/test/missing", key));
      responses.add(http.get("/v1/test/webhooks", key));
      responses.add(http.get("/v1/test/number?value=x", key));
      responses.add(http.post(BAITS, key, "{\"label\": null}"));
    }
    for (int i = 0; i < responses.size(); i++) {
      HttpResponse<String> response = responses.get(i);
      expected.merge(Integer.toString(response.statusCode()), 1, Integer::sum);
      assertQuota(response, BURST - 1 - i);
    }

    assertThat(expected)
        .containsEntry("200", 20)
        .containsEntry("404", 20)
        .containsEntry("403", 20)
        .containsEntry("422", 20)
        .containsEntry("500", 20);
    // O POST que o banco recusou não deixou linha: a transação foi desfeita e a ficha, gasta.
    assertThat(db.baitLabels(f.x1)).doesNotContainNull();
    assertRateLimited(http.get("/v1/test/boom", key), "1");
  }

  /** O POST recusado pelo limite não chega ao controller nem grava. */
  @Test
  void limitedPostNeverReachesTheController() throws Exception {
    exhaust(f.x1Key);
    int calls = ApiTestController.BODY_CALLS.get();

    HttpResponse<String> refused =
        http.post(BAITS, bearer(f.x1Key), "{\"label\": \"after-the-limit\"}");

    assertRateLimited(refused, "1");
    assertThat(ApiTestController.BODY_CALLS.get()).isEqualTo(calls);
    assertThat(db.baitLabels(f.x1)).doesNotContain("after-the-limit");
  }

  @Test
  void exhaustedCredentialDoesNotAffectAnyOtherCredential() {
    exhaust(f.x1Key);
    exhaust(f.xOrgKey);

    assertRateLimited(http.get(BAITS, bearer(f.x1Key)), "1");
    assertRateLimited(http.get(BAITS + "?account_id=" + f.x1, bearer(f.xOrgKey)), "1");
    for (Credential other :
        List.of(f.x1ReadOnly, f.x2Key, f.x3SandboxKey, f.y1Key, f.z1Key, f.yOrgKey)) {
      HttpResponse<String> response = http.get(BAITS, bearer(other));
      assertThat(response.statusCode()).as(other.toString()).isIn(200, 422);
      assertQuota(response, BURST - 1);
    }
    // A chave ak_test_ da mesma organização tem o balde dela.
    HttpResponse<String> sandbox =
        http.get("/v1/test/organization/baits", bearer(f.xOrgSandboxKey));
    assertThat(sandbox.statusCode()).isEqualTo(200);
    assertQuota(sandbox, BURST - 1);
  }

  /** Ataque: endereço de origem e {@code X-Forwarded-For} diferentes a cada requisição. */
  @Test
  void changingTheSourceAddressDoesNotFreeTheCredential() {
    List<HttpResponse<String>> responses = new ArrayList<>();
    for (int i = 0; i <= BURST; i++) {
      Map<String, String> headers = new LinkedHashMap<>(ApiHttp.auth(bearer(f.x1Key)));
      headers.put(RemoteAddressFromTheTest.HEADER, documentationAddress(i));
      headers.put("X-Forwarded-For", documentationAddress(i + 1_000));
      responses.add(http.send("GET", BAITS, headers, null));
    }

    for (int i = 0; i < BURST; i++) {
      assertThat(responses.get(i).statusCode()).as("request %d", i + 1).isEqualTo(200);
    }
    assertRateLimited(responses.get(BURST), "1");
  }

  /**
   * Nenhum 429 sem {@code Retry-After}: pela origem por credencial, sempre com o valor; com o
   * armazenamento fora do ar (privilégio da tabela retirado do {@code app_api}), nenhum 429.
   */
  @Test
  void every429CarriesRetryAfterAndAStoreFailureNeverAnswers429() throws Exception {
    List<HttpResponse<String>> refused = new ArrayList<>();
    for (Credential credential : List.of(f.x1Key, f.x2Key, f.y1Key)) {
      exhaust(credential);
      for (int i = 0; i < 3; i++) {
        refused.add(http.get(BAITS, bearer(credential)));
      }
    }
    assertThat(refused).allSatisfy(response -> assertRateLimited(response, "1"));

    List<HttpResponse<String>> duringTheFailure = new ArrayList<>();
    try (Connection admin = db.admin();
        Statement statement = admin.createStatement()) {
      statement.execute("REVOKE ALL ON public.rate_limit_bucket FROM app_api");
      try {
        for (int i = 0; i < BURST + 20; i++) {
          duringTheFailure.add(http.get(BAITS, bearer(f.z1Key)));
        }
      } finally {
        statement.execute(
            "GRANT SELECT, INSERT, UPDATE, DELETE ON public.rate_limit_bucket TO app_api");
      }
    }
    assertThat(duringTheFailure)
        .allSatisfy(response -> {
          assertThat(response.statusCode()).isEqualTo(200);
          assertThat(response.headers().firstValue("Retry-After")).isEmpty();
          assertThat(response.headers().firstValue(RateLimitHeaders.REMAINING)).isEmpty();
        });
  }

  private void exhaust(Credential credential) {
    String path = credential.accountId() == null ? "/v1/test/organization/baits" : BAITS;
    for (int i = 0; i < BURST; i++) {
      assertThat(http.get(path, bearer(credential)).statusCode()).isEqualTo(200);
    }
  }

  private static void assertRateLimited(HttpResponse<String> response, String retryAfter) {
    assertThat(response.statusCode()).isEqualTo(429);
    assertThat(response.headers().firstValue("Retry-After")).contains(retryAfter);
    assertThat(response.headers().firstValue(RateLimitHeaders.LIMIT)).contains("600");
    assertThat(response.headers().firstValue(RateLimitHeaders.REMAINING)).contains("0");
    assertThat(response.headers().firstValue(RateLimitHeaders.RESET)).contains(retryAfter);
    assertThat(response.headers().firstValue("Content-Type")).contains("application/json");
    assertThat(json(response).path("error").path("code").asString()).isEqualTo("rate_limited");
    assertThat(json(response).path("request_id").asString())
        .isEqualTo(response.headers().firstValue("X-Request-Id").orElseThrow());
  }

  /** Cabeçalhos de limite restante depois do consumo desta requisição. */
  private static void assertQuota(HttpResponse<String> response, int remaining) {
    assertThat(response.headers().firstValue(RateLimitHeaders.LIMIT)).contains("600");
    assertThat(response.headers().firstValue(RateLimitHeaders.REMAINING))
        .contains(Integer.toString(remaining));
    assertThat(response.headers().firstValue(RateLimitHeaders.RESET))
        .contains(remaining == 0 ? "1" : "0");
  }

  /** Endereço de documentação (RFC 5737 e RFC 3849) diferente para cada {@code i}. */
  private static String documentationAddress(int i) {
    return switch (i % 4) {
      case 0 -> "192.0.2." + (i % 250 + 1);
      case 1 -> "198.51.100." + (i % 250 + 1);
      case 2 -> "203.0.113." + (i % 250 + 1);
      default -> "2001:db8::" + Integer.toHexString(i + 1);
    };
  }

  /**
   * Troca o endereço remoto que a aplicação vê pelo valor do cabeçalho de teste, antes de qualquer
   * outro filtro da aplicação, como se cada requisição chegasse de outra origem.
   */
  @TestConfiguration(proxyBeanMethods = false)
  static class RemoteAddressFromTheTest {

    static final String HEADER = "X-Test-Remote-Address";

    @Bean
    FilterRegistrationBean<Filter> remoteAddressFromTheTest() {
      Filter filter =
          (request, response, chain) -> {
            String address = ((HttpServletRequest) request).getHeader(HEADER);
            if (address == null) {
              chain.doFilter(request, response);
              return;
            }
            chain.doFilter(
                new HttpServletRequestWrapper((HttpServletRequest) request) {
                  @Override
                  public String getRemoteAddr() {
                    return address;
                  }

                  @Override
                  public String getRemoteHost() {
                    return address;
                  }
                },
                response);
          };
      FilterRegistrationBean<Filter> registration = new FilterRegistrationBean<>(filter);
      registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 1);
      return registration;
    }
  }
}
