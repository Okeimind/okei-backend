package io.github.okeimind.api.security;

import static io.github.okeimind.api.security.ApiFixtures.bearer;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.TestRoutesSecurity;
import io.github.okeimind.api.internal.ratelimit.BucketAdmission;
import io.github.okeimind.api.internal.ratelimit.BucketCeiling;
import io.github.okeimind.api.internal.ratelimit.BucketStateRepository;
import io.github.okeimind.api.internal.ratelimit.NewKeyRateCeiling;
import io.github.okeimind.api.internal.ratelimit.PostgresBucketTable;
import io.github.okeimind.api.ratelimit.PublicRouteTestController;
import io.github.okeimind.api.security.RateLimitIT.RemoteAddressFromTheTest;
import io.github.okeimind.db.CredentialFixtures.Credential;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;

/**
 * Teto de linhas novas por minuto nas classes por endereço e na do {@code key_id}, com o teto em 4
 * no IPv4, em 5 no IPv6 e em 7 no {@code key_id}, pelo servidor real e com o banco: quem troca de
 * rede de 64 bits a cada requisição cria no máximo 5 linhas da classe, a chave que já tem linha
 * continua no seu balde, e o lugar volta um minuto depois. O que decide o IPv6 novo acima do teto,
 * o balde do bloco dele, fica com o {@link PrefixBucketAttackIT}; aqui, as redes são de um bloco, e
 * o fator é 16, para esgotá-lo com menos requisições. Os tempos do limitador ficam em 5 s: no prazo
 * de produção, uma parada da máquina levaria a requisição ao balde local, sem passar pelo teto.
 */
@Import({RemoteAddressFromTheTest.class, TestRoutesSecurity.class, PublicRouteTestController.class})
@TestPropertySource(
    properties = {
      "okei.ratelimit.prefix-bucket-factor=16",
      "okei.ratelimit.public-routes.sign.max-new-buckets-per-minute.ipv4=4",
      "okei.ratelimit.public-routes.sign.max-new-buckets-per-minute.ipv6=5",
      "okei.ratelimit.public-routes.validate-by-code.max-new-buckets-per-minute.ipv4=4",
      "okei.ratelimit.public-routes.validate-by-code.max-new-buckets-per-minute.ipv6=5",
      "okei.ratelimit.auth-failures.per-ip.max-new-buckets-per-minute.ipv4=4",
      "okei.ratelimit.auth-failures.per-ip.max-new-buckets-per-minute.ipv6=5",
      "okei.ratelimit.auth-failures.per-key-id.max-new-buckets-per-minute=7",
      "okei.api.rate-limit.lock-timeout=5s",
      "okei.api.rate-limit.statement-timeout=5s",
      "okei.api.rate-limit.socket-timeout=10s",
      "okei.api.rate-limit.store-timeout=5s"
    })
class NewKeyRateCeilingIT extends ApiTestBase {

  private static final int CEILING = 5;
  private static final int IPV4_CEILING = 4;
  private static final int KEY_ID_CEILING = 7;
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
  void manyNetworksCreateNoMoreThanTheCeilingAndTheKnownOnesKeepTheirBuckets() {
    for (int i = 0; i < 300; i++) {
      assertThat(sign(network(i))).as("network %d", i + 1).isEqualTo(200);
    }
    assertThat(db.rateLimitBucketKeys()).hasSize(CEILING);

    // A que tem linha continua no limite dela.
    for (int i = 0; i < SIGN_PER_MINUTE - 1; i++) {
      assertThat(sign(network(0))).as("known %d", i + 2).isEqualTo(200);
    }
    assertThat(sign(network(0))).isEqualTo(429);
    assertThat(sign(network(1))).isEqualTo(200);
    assertThat(db.rateLimitBucketKeys()).hasSize(CEILING);
  }

  @Test
  void manyIpv4AddressesSignWithoutLimitAboveTheCeiling() {
    for (int i = 0; i < 250; i++) {
      assertThat(sign(address(i))).as("address %d", i + 1).isEqualTo(200);
    }
    for (int i = 0; i < SIGN_PER_MINUTE * 2; i++) {
      assertThat(sign(address(249))).isEqualTo(200);
    }
    assertThat(db.rateLimitBucketKeys()).hasSize(IPV4_CEILING);
  }

  @Test
  void manyIpv4AddressesShareTheOverflowBucketOnTheValidator() {
    for (int i = 0; i < IPV4_CEILING + CODE_PER_MINUTE; i++) {
      assertThat(byCode(address(i)).statusCode()).as("address %d", i + 1).isEqualTo(200);
    }
    for (int i = 50; i < 250; i++) {
      HttpResponse<String> refused = byCode(address(i));
      assertThat(refused.statusCode()).isEqualTo(429);
      assertThat(refused.headers().firstValue("Retry-After")).contains("3");
    }
    assertThat(db.rateLimitBucketKeys()).hasSize(IPV4_CEILING);

    // O transbordo esgotado não alcança quem já tem linha nem as outras classes.
    for (int i = 0; i < CODE_PER_MINUTE - 1; i++) {
      assertThat(byCode(address(0)).statusCode()).as("known %d", i + 2).isEqualTo(200);
    }
    assertThat(byCode(address(0)).statusCode()).isEqualTo(429);
    assertThat(sign(address(250))).isEqualTo(200);
    assertThat(db.rateLimitBucketKeys()).hasSize(IPV4_CEILING + 1);
  }

  @Test
  void manyIpv4AddressesShareTheOverflowBucketOfTheFailuresAndTheCorrectCredentialPasses() {
    for (int i = 0; i < IPV4_CEILING + FAILURES_PER_MINUTE; i++) {
      assertThat(failure(address(i))).as("address %d", i + 1).isEqualTo(401);
    }
    for (int i = 100; i < 200; i++) {
      assertThat(failure(address(i))).isEqualTo(429);
    }
    assertThat(db.rateLimitBucketKeys()).hasSize(IPV4_CEILING);

    assertThat(failure(address(0))).isEqualTo(401);
    assertThat(api(address(199), bearer(f.x1Key))).isEqualTo(200);
  }

  /** Um ataque por muitas redes de 64 bits não muda nada para quem chega em IPv4. */
  @Test
  void exhaustedIpv6LeavesANewIpv4WithItsOwnBucketInEveryClass() {
    // Mais do que o balde do bloco aprova em qualquer das três classes.
    for (int i = 0; i < 500; i++) {
      sign(network(i));
      byCode(network(i));
      failure(network(i));
    }
    assertThat(sign(network(500))).isEqualTo(429);
    assertThat(byCode(network(500)).statusCode()).isEqualTo(429);
    assertThat(failure(network(500))).isEqualTo(429);
    assertThat(db.rateLimitBucketKeys()).hasSize(CEILING * 3);

    String address = "203.0.113.7";
    for (int i = 0; i < SIGN_PER_MINUTE; i++) {
      assertThat(sign(address)).as("sign %d", i + 1).isEqualTo(200);
    }
    assertThat(sign(address)).isEqualTo(429);
    for (int i = 0; i < CODE_PER_MINUTE; i++) {
      assertThat(byCode(address).statusCode()).as("code %d", i + 1).isEqualTo(200);
    }
    assertThat(byCode(address).statusCode()).isEqualTo(429);
    for (int i = 0; i < FAILURES_PER_MINUTE; i++) {
      assertThat(failure(address)).as("failure %d", i + 1).isEqualTo(401);
    }
    assertThat(failure(address)).isEqualTo(429);
    assertThat(db.rateLimitBucketKeys()).hasSize(CEILING * 3 + 3);
  }

  /** O IPv4 tem o teto dele, e esgotá-lo também não fecha o IPv6. */
  @Test
  void exhaustedIpv4StopsAtItsCeilingAndLeavesIpv6Open() {
    for (int i = 1; i <= 50; i++) {
      assertThat(sign("198.51.100." + i)).isEqualTo(200);
    }
    assertThat(db.rateLimitBucketKeys()).hasSize(IPV4_CEILING);

    for (int i = 0; i < 50; i++) {
      assertThat(sign(network(i))).isEqualTo(200);
    }
    assertThat(db.rateLimitBucketKeys()).hasSize(IPV4_CEILING + CEILING);
  }

  /** O {@code key_id} inventado acima do teto do minuto gasta do transbordo, sem criar linha. */
  @Test
  void inventedKeyIdsCreateNoMoreThanTheCeilingAndShareTheOverflowInTheTable() {
    Credential victim = f.x1Key;
    assertThat(api(network(0), AuthFailureThrottleIT.wrongSecret(victim.keyId()))).isEqualTo(401);
    for (int i = 1; i < KEY_ID_CEILING + FAILURES_PER_MINUTE; i++) {
      // Vinte falhas por rede: o balde do endereço nunca é quem recusa.
      assertThat(api(network(i / 20), AuthFailureThrottleIT.invented()))
          .as("invented %d", i)
          .isEqualTo(401);
    }
    for (int i = 0; i < 10; i++) {
      assertThat(api(network(2), AuthFailureThrottleIT.invented())).isEqualTo(429);
    }
    // As 7 do key_id, a do transbordo e as das três redes.
    assertThat(db.rateLimitBucketKeys()).hasSize(KEY_ID_CEILING + 1 + 3);

    // Quem já tem linha segue no seu balde, e a credencial correta passa.
    assertThat(api(network(2), AuthFailureThrottleIT.wrongSecret(victim.keyId()))).isEqualTo(401);
    assertThat(api(network(2), bearer(victim))).isEqualTo(200);

    clock.advance(WINDOW);
    int before = db.rateLimitBucketKeys().size();
    for (int i = 0; i < KEY_ID_CEILING * 2; i++) {
      assertThat(api(network(0), AuthFailureThrottleIT.invented())).isEqualTo(401);
    }
    assertThat(db.rateLimitBucketKeys()).hasSize(before + KEY_ID_CEILING);
  }

  /**
   * Duas instâncias sobre a mesma tabela, que contaram as linhas no mesmo instante: o excesso sobre
   * o teto da tabela chega a um teto por minuto, e a contagem seguinte fecha a entrada.
   */
  @Test
  void twoInstancesWithAStaleCountPassTheTableCeilingByOneMinuteCeiling() {
    int tableCeiling = 20;
    byte[] prefix = {1, 2, 3, 4};
    PostgresBucketTable table = new PostgresBucketTable(dataSource, prefix);
    BucketStateRepository store =
        BucketStateRepository.postgres(dataSource, clock, Duration.ofSeconds(5));
    for (int i = 0; i < tableCeiling - CEILING; i++) {
      store.tryConsume(key(prefix, i), 1, 30, 30);
    }
    BucketAdmission one = instance(table, tableCeiling);
    BucketAdmission other = instance(table, tableCeiling);

    assertThat(one.admits(key(prefix, 100))).isTrue();
    assertThat(other.admits(key(prefix, 200))).isTrue();
    store.tryConsume(key(prefix, 100), 1, 30, 30);
    store.tryConsume(key(prefix, 200), 1, 30, 30);
    clock.advance(Duration.ofMillis(999));
    for (int i = 1; i < 50; i++) {
      if (one.admits(key(prefix, 100 + i))) {
        store.tryConsume(key(prefix, 100 + i), 1, 30, 30);
      }
      if (other.admits(key(prefix, 200 + i))) {
        store.tryConsume(key(prefix, 200 + i), 1, 30, 30);
      }
    }
    assertThat(table.countUpTo(1_000)).isEqualTo(tableCeiling + CEILING);

    clock.advance(Duration.ofMillis(1));
    assertThat(one.admits(key(prefix, 160))).isFalse();
    assertThat(other.admits(key(prefix, 260))).isFalse();
  }

  private BucketAdmission instance(PostgresBucketTable table, int tableCeiling) {
    BucketCeiling rows = new BucketCeiling(table, tableCeiling, clock);
    return new NewKeyRateCeiling(table::contains, CEILING, clock, rows::reserve);
  }

  private static byte[] key(byte[] prefix, int i) {
    byte[] key = Arrays.copyOf(prefix, 32);
    key[30] = (byte) (i >> 8);
    key[31] = (byte) i;
    return key;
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

  private static String address(int i) {
    return "198.51.100." + (i + 1);
  }

  /** Um endereço da {@code i}-ésima rede de 64 bits. */
  private static String network(int i) {
    return "2001:db8:1:" + Integer.toHexString(i + 1) + "::1";
  }
}
