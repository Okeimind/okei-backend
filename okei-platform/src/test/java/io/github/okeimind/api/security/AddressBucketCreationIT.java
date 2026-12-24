package io.github.okeimind.api.security;

import static io.github.okeimind.api.security.ApiFixtures.bearer;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.TestRoutesSecurity;
import io.github.okeimind.api.ratelimit.PublicRouteTestController;
import io.github.okeimind.api.security.RateLimitIT.RemoteAddressFromTheTest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;

/**
 * Teto de linhas novas por minuto nas classes por endereço, com o teto em 5, pelo servidor real e
 * com o banco: quem troca de rede de 64 bits a cada requisição cria no máximo 5 linhas da classe, a
 * chave que já tem linha continua no seu balde, e o lugar volta um minuto depois. Os tempos do
 * limitador ficam em 5 s: no prazo de produção, uma parada da máquina levaria a requisição ao balde
 * local, sem passar pelo teto.
 */
@Import({RemoteAddressFromTheTest.class, TestRoutesSecurity.class, PublicRouteTestController.class})
@TestPropertySource(
    properties = {
      "okei.ratelimit.public-routes.sign.max-new-buckets-per-minute=5",
      "okei.ratelimit.public-routes.validate-by-code.max-new-buckets-per-minute=5",
      "okei.ratelimit.auth-failures.per-ip.max-new-buckets-per-minute=5",
      "okei.api.rate-limit.lock-timeout=5s",
      "okei.api.rate-limit.statement-timeout=5s",
      "okei.api.rate-limit.store-timeout=5s"
    })
class AddressBucketCreationIT extends ApiTestBase {

  private static final int CEILING = 5;
  private static final int SIGN_PER_MINUTE = 30;
  private static final int CODE_PER_MINUTE = 20;
  private static final int FAILURES_PER_MINUTE = 30;
  private static final Duration WINDOW = Duration.ofMinutes(1);

  /** O teto e o balde de transbordo que outro teste usou voltam cheios. */
  @BeforeEach
  void passTheWindow() {
    clock.advance(WINDOW.multipliedBy(2));
  }

  @Test
  void manyNetworksCreateNoMoreThanTheCeilingAndSigningIsNeverRefused() {
    for (int i = 0; i < 300; i++) {
      assertThat(sign(network(i))).as("network %d", i + 1).isEqualTo(200);
    }
    assertThat(db.rateLimitBucketKeys()).hasSize(CEILING);

    // A rede sem linha segue sem limite, e a que tem linha continua no limite dela.
    for (int i = 0; i < SIGN_PER_MINUTE * 2; i++) {
      assertThat(sign(network(299))).isEqualTo(200);
    }
    for (int i = 0; i < SIGN_PER_MINUTE - 1; i++) {
      assertThat(sign(network(0))).as("known %d", i + 2).isEqualTo(200);
    }
    assertThat(sign(network(0))).isEqualTo(429);
    assertThat(sign(network(1))).isEqualTo(200);
    assertThat(db.rateLimitBucketKeys()).hasSize(CEILING);
  }

  @Test
  void manyNetworksShareTheOverflowBucketOnTheValidator() {
    for (int i = 0; i < CEILING + CODE_PER_MINUTE; i++) {
      assertThat(byCode(network(i)).statusCode()).as("network %d", i + 1).isEqualTo(200);
    }
    for (int i = 100; i < 300; i++) {
      HttpResponse<String> refused = byCode(network(i));
      assertThat(refused.statusCode()).isEqualTo(429);
      assertThat(refused.headers().firstValue("Retry-After")).contains("3");
    }
    assertThat(db.rateLimitBucketKeys()).hasSize(CEILING);

    // O transbordo esgotado não alcança quem já tem linha nem as outras classes.
    for (int i = 0; i < CODE_PER_MINUTE - 1; i++) {
      assertThat(byCode(network(0)).statusCode()).as("known %d", i + 2).isEqualTo(200);
    }
    assertThat(byCode(network(0)).statusCode()).isEqualTo(429);
    assertThat(sign(network(300))).isEqualTo(200);
    assertThat(db.rateLimitBucketKeys()).hasSize(CEILING + 1);
  }

  @Test
  void manyNetworksShareTheOverflowBucketOfTheFailuresAndTheCorrectCredentialPasses() {
    for (int i = 0; i < CEILING + FAILURES_PER_MINUTE; i++) {
      assertThat(failure(network(i))).as("network %d", i + 1).isEqualTo(401);
    }
    for (int i = 100; i < 200; i++) {
      assertThat(failure(network(i))).isEqualTo(429);
    }
    assertThat(db.rateLimitBucketKeys()).hasSize(CEILING);

    assertThat(failure(network(0))).isEqualTo(401);
    assertThat(api(network(199), bearer(f.x1Key))).isEqualTo(200);
  }

  @Test
  void roomReturnsAMinuteAfterTheCreations() {
    for (int i = 0; i < 20; i++) {
      sign(network(i));
    }
    assertThat(db.rateLimitBucketKeys()).hasSize(CEILING);

    clock.advance(WINDOW.minusMillis(1));
    sign(network(30));
    assertThat(db.rateLimitBucketKeys()).hasSize(CEILING);

    clock.advance(Duration.ofMillis(1));
    for (int i = 40; i < 60; i++) {
      sign(network(i));
    }
    assertThat(db.rateLimitBucketKeys()).hasSize(CEILING * 2);
  }

  private int sign(String address) {
    return http.send(
            "POST",
            PublicRouteTestController.SIGN,
            Map.of(RemoteAddressFromTheTest.HEADER, address),
            null)
        .statusCode();
  }

  private HttpResponse<String> byCode(String address) {
    return http.send(
        "GET",
        "/test/public/validate/code-1",
        Map.of(RemoteAddressFromTheTest.HEADER, address),
        null);
  }

  /** Falha sem chave legível, que conta só no balde do endereço. */
  private int failure(String address) {
    return api(address, null);
  }

  private int api(String address, @Nullable String authorization) {
    Map<String, String> headers = new HashMap<>();
    headers.put(RemoteAddressFromTheTest.HEADER, address);
    if (authorization != null) {
      headers.put("Authorization", authorization);
    }
    return http.send("GET", "/v1/test/baits", headers, null).statusCode();
  }

  /** Um endereço da {@code i}-ésima rede de 64 bits. */
  private static String network(int i) {
    return "2001:db8:1:" + Integer.toHexString(i + 1) + "::1";
  }
}
