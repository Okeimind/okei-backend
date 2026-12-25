package io.github.okeimind.api.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.api.internal.ratelimit.BucketAdmission;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

/**
 * Baldes das falhas de autenticação, com o balde local decidindo: a 31ª falha do mesmo endereço, e
 * a do mesmo {@code key_id} vinda de endereços diferentes, recebem a espera do 429; toda falha
 * conta nos dois baldes; sem {@code key_id}, só no do endereço; e o {@code key_id} sem lugar na
 * tabela gasta do balde de transbordo.
 */
class AuthFailureLimiterTest {

  private final TestLimiters limiters = new TestLimiters();

  @AfterEach
  void close() {
    limiters.close();
  }

  @Test
  void thirtyFirstFailureOfAnAddressWaitsWhateverTheKeyId() {
    AuthFailureLimiter failures = limiter(30, 30, BucketAdmission.ANY);
    for (int i = 0; i < 30; i++) {
      assertThat(failed(failures, 1, "key-" + i)).as("failure %d", i + 1).isEmpty();
    }

    assertThat(failed(failures, 1, "key-new")).contains(Duration.ofSeconds(2));
    assertThat(failed(failures, 1, null)).contains(Duration.ofSeconds(2));
    assertThat(failed(failures, 2, "key-other")).isEmpty();

    limiters.clock.advance(Duration.ofSeconds(2));
    assertThat(failed(failures, 1, "key-later")).isEmpty();
    assertThat(failed(failures, 1, "key-later")).isPresent();
  }

  @Test
  void thirtyFirstFailureOfAKeyIdWaitsWhateverTheAddress() {
    AuthFailureLimiter failures = limiter(30, 30, BucketAdmission.ANY);
    for (int i = 0; i < 30; i++) {
      assertThat(failed(failures, i, "key")).as("failure %d", i + 1).isEmpty();
    }

    assertThat(failed(failures, 31, "key")).contains(Duration.ofSeconds(2));
    assertThat(failed(failures, 31, "other")).isEmpty();
  }

  /** A falha recusada pelo endereço também gasta do {@code key_id}. */
  @Test
  void failureCountsOnBothBucketsEvenWhenTheFirstIsExhausted() {
    AuthFailureLimiter failures = limiter(5, 30, BucketAdmission.ANY);
    for (int i = 0; i < 30; i++) {
      failed(failures, 1, "key");
    }

    assertThat(failed(failures, 2, "key")).contains(Duration.ofSeconds(2));
  }

  @Test
  void waitIsTheLargerOfTheTwo() {
    AuthFailureLimiter failures = limiter(60, 5, BucketAdmission.ANY);
    for (int i = 0; i < 60; i++) {
      failed(failures, 1, "key");
    }

    assertThat(failed(failures, 1, "key")).contains(Duration.ofSeconds(12));
    assertThat(failed(failures, 1, null)).contains(Duration.ofSeconds(1));
  }

  @Test
  void requestWithoutAReadableKeyCountsOnlyOnTheAddress() {
    AuthFailureLimiter failures = limiter(30, 30, BucketAdmission.ANY);

    failed(failures, 1, null);

    assertThat(consultations(BucketClass.AUTH_FAILURE_IP)).isEqualTo(1);
    assertThat(consultations(BucketClass.AUTH_FAILURE_KEY_ID)).isZero();
  }

  /** Sem lugar na tabela, todo {@code key_id} novo divide um balde. */
  @Test
  void keyIdsWithoutRoomInTheTableShareOneOverflowBucket() {
    AuthFailureLimiter failures = limiter(30, 30, key -> false);
    for (int i = 0; i < 30; i++) {
      assertThat(failed(failures, i, "key-" + i)).as("failure %d", i + 1).isEmpty();
    }

    assertThat(failed(failures, 31, "key-31")).contains(Duration.ofSeconds(2));
    assertThat(
            limiters
                .registry
                .get(RateLimitSignals.DECISION_METRIC)
                .tags("bucket", "auth_failure_key_id", "result", "table_full")
                .counter()
                .count())
        .isEqualTo(31);
  }

  /** As linhas da classe ficam na faixa do prefixo, e o transbordo e os endereços, fora dela. */
  @Test
  void onlyTheKeyIdBucketsStartWithTheClassPrefix() {
    PerMinutePolicy policy = new PerMinutePolicy(30);
    byte[] prefix = limiters.keys.classPrefix(BucketClass.AUTH_FAILURE_KEY_ID);

    assertThat(limiters.keys.keyId("key-1", policy))
        .hasSize(32)
        .startsWith(prefix)
        .isEqualTo(limiters.keys.keyId("key-1", policy))
        .isNotEqualTo(limiters.keys.keyId("key-2", policy));
    byte[] overflow = limiters.keys.overflow(BucketClass.AUTH_FAILURE_KEY_ID, policy);
    assertThat(overflow).hasSize(32);
    assertThat(Arrays.copyOf(overflow, prefix.length)).isNotEqualTo(prefix);
  }

  /** Nem o endereço nem o {@code key_id} aparecem na chave que vai para a tabela. */
  @Test
  void bucketKeysAreDigestsWithoutTheAddressOrTheKeyId() {
    PerMinutePolicy policy = new PerMinutePolicy(30);
    InetAddress ip = InetAddress.ofLiteral("203.0.113.7");
    byte[] address =
        limiters.keys.address(BucketClass.AUTH_FAILURE_IP, ClientAddress.of(ip, 64), policy);

    assertThat(address)
        .hasSize(32)
        .isNotEqualTo(
            limiters.keys.address(BucketClass.PUBLIC_SIGN, ClientAddress.of(ip, 64), policy));
    assertThat(HexFormat.of().formatHex(address)).doesNotContain("cb007107");
    assertThat(new String(address, StandardCharsets.ISO_8859_1)).doesNotContain("203.0", "cb00");
    assertThat(new String(limiters.keys.keyId("abcdef", policy), StandardCharsets.ISO_8859_1))
        .doesNotContain("abc");
    // Sem a chave do HMAC, o resumo não se refaz.
    assertThat(
            new BucketKeys(TestLimiters.randomBytes())
                .address(BucketClass.AUTH_FAILURE_IP, ClientAddress.of(ip, 64), policy))
        .isNotEqualTo(address);
  }

  @Test
  void toStringShowsNothing() {
    assertThat(limiter(30, 30, BucketAdmission.ANY)).hasToString("AuthFailureLimiter[redacted]");
  }

  private AuthFailureLimiter limiter(long perIp, long perKeyId, BucketAdmission admission) {
    PerMinutePolicy keyIdPolicy = new PerMinutePolicy(perKeyId);
    return new AuthFailureLimiter(
        limiters.keys,
        AddressRateLimitPropertiesTest.bound(Map.of()).clientIpResolver(new SimpleMeterRegistry()),
        new AddressLimiter(
            limiters.keys,
            BucketClass.AUTH_FAILURE_IP,
            new PerMinutePolicy(perIp),
            limiters.limiters.of(BucketClass.AUTH_FAILURE_IP, 1_000),
            AddressAdmission.ANY,
            limiters.prefixes(BucketClass.AUTH_FAILURE_IP, new PerMinutePolicy(perIp))),
        limiters.limiters.of(
            BucketClass.AUTH_FAILURE_KEY_ID,
            1_000,
            admission,
            limiters.keys.overflow(BucketClass.AUTH_FAILURE_KEY_ID, keyIdPolicy)),
        keyIdPolicy);
  }

  private static Optional<Duration> failed(
      AuthFailureLimiter failures, int address, @Nullable String keyId) {
    MockHttpServletRequest request = new MockHttpServletRequest();
    request.setRemoteAddr("198.51.100." + (address + 1));
    return failures.failed(request, keyId);
  }

  /** Cada consulta ao armazenamento de teste falha e conta uma vez. */
  private double consultations(BucketClass bucketClass) {
    return limiters.registry.getMeters().stream()
        .filter(meter -> bucketClass.label().equals(meter.getId().getTag("bucket")))
        .mapToDouble(meter -> meter.measure().iterator().next().getValue())
        .sum();
  }
}
