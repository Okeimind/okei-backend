package io.github.okeimind.api.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.api.error.AccessErrorResponses;
import io.github.okeimind.api.internal.ratelimit.LocalBuckets;
import io.github.okeimind.api.internal.ratelimit.StoreResult.Batch;
import io.github.okeimind.iam.CredentialIdentity;
import io.github.okeimind.shared.DomainException;
import io.github.okeimind.shared.ErrorStatus;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.web.MockHttpServletRequest;

/**
 * Decisão e cota a partir do resultado do balde: o grupo de uma chave decidido num comando (as
 * aprovadas com o saldo como se tivessem consumido uma depois da outra, as outras com 429), o balde
 * local, o grupo cheio e o {@code Retry-After}, inteiro, arredondado para cima, entre 1 segundo e a
 * janela completa do balde, mesmo com valor absurdo vindo do armazenamento. Também a chave do
 * balde, separada por ambiente.
 */
class RateLimitDecisionTest {

  private static final RateLimitPolicy POLICY = RateLimitPolicy.DEFAULT;
  private static final long MILLI = Duration.ofMillis(1).toNanos();

  @Test
  void approvedMembersOfAGroupSeeTheBalanceInArrivalOrder() {
    // Grupo de 5, com 3 fichas no balde: as 3 primeiras passam, o saldo final é 0.
    Batch batch = new Batch(5, 3, 0, 100 * MILLI, 0);

    assertThat(CredentialRateLimiter.fromBatch(POLICY, 0, batch))
        .isEqualTo(new RateLimitDecision.Allowed(new RateLimitQuota(600, 2, 0)));
    assertThat(CredentialRateLimiter.fromBatch(POLICY, 1, batch))
        .isEqualTo(new RateLimitDecision.Allowed(new RateLimitQuota(600, 1, 0)));
    assertThat(CredentialRateLimiter.fromBatch(POLICY, 2, batch))
        .isEqualTo(new RateLimitDecision.Allowed(new RateLimitQuota(600, 0, 1)));
    for (int refused : List.of(3, 4)) {
      assertThat(CredentialRateLimiter.fromBatch(POLICY, refused, batch))
          .isEqualTo(
              new RateLimitDecision.Limited(new RateLimitQuota(600, 0, 1), Duration.ofMillis(100)));
    }
  }

  @Test
  void singleRequestWithTokensLeftHasNoWait() {
    assertThat(CredentialRateLimiter.fromBatch(POLICY, 0, new Batch(1, 1, 42, 0, 0)))
        .isEqualTo(new RateLimitDecision.Allowed(new RateLimitQuota(600, 42, 0)));
  }

  @Test
  void refusedWaitsForOneTokenRoundedUp() {
    RateLimitDecision decision =
        CredentialRateLimiter.fromBatch(POLICY, 0, new Batch(1, 0, 0, 100 * MILLI, 0));

    assertThat(decision)
        .isEqualTo(
            new RateLimitDecision.Limited(new RateLimitQuota(600, 0, 1), Duration.ofMillis(100)));
    assertThat(retryAfter(((RateLimitDecision.Limited) decision).retryAfter())).isEqualTo("1");
  }

  @Test
  void absurdWaitFromTheStoreIsCappedAtTheFullWindow() {
    RateLimitDecision.Limited limited =
        (RateLimitDecision.Limited)
            CredentialRateLimiter.fromBatch(POLICY, 0, new Batch(1, 0, 0, Long.MAX_VALUE, 0));

    assertThat(limited.retryAfter()).isEqualTo(POLICY.window()).isEqualTo(Duration.ofSeconds(10));
    assertThat(limited.quota().resetSeconds()).isEqualTo(10);
    assertThat(retryAfter(limited.retryAfter())).isEqualTo("10");
  }

  @Test
  void zeroOrNegativeWaitFromTheStoreStillWaitsOneSecond() {
    for (long wait : List.of(0L, -5L)) {
      RateLimitDecision.Limited limited =
          (RateLimitDecision.Limited)
              CredentialRateLimiter.fromBatch(POLICY, 0, new Batch(1, 0, -3, wait, 0));

      assertThat(limited.retryAfter()).isPositive();
      assertThat(retryAfter(limited.retryAfter())).isEqualTo("1");
      assertThat(limited.quota()).isEqualTo(new RateLimitQuota(600, 0, 1));
    }
  }

  @Test
  void windowOfTheFloorPolicyIsOneMinute() {
    RateLimitDecision.Limited limited =
        (RateLimitDecision.Limited)
            CredentialRateLimiter.fromBatch(
                new RateLimitPolicy(60, 60), 0, new Batch(1, 0, 0, Long.MAX_VALUE, 0));

    assertThat(retryAfter(limited.retryAfter())).isEqualTo("60");
    assertThat(limited.quota().limitPerMinute()).isEqualTo(60);
  }

  @Test
  void fullGroupIsRefusedWithRetryAfterOneAndNoTokensLeft() {
    RateLimitDecision.Limited limited =
        (RateLimitDecision.Limited) CredentialRateLimiter.queueFull(POLICY);

    assertThat(limited.quota()).isEqualTo(new RateLimitQuota(600, 0, 1));
    assertThat(retryAfter(limited.retryAfter())).isEqualTo("1");
  }

  @Test
  void localBucketDecidesWithItsOwnBalance() {
    assertThat(CredentialRateLimiter.fromLocal(POLICY, new LocalBuckets.Decision.Approved(7, 0)))
        .isEqualTo(new RateLimitDecision.Allowed(new RateLimitQuota(600, 7, 0)));
    assertThat(
            CredentialRateLimiter.fromLocal(
                POLICY, new LocalBuckets.Decision.Approved(0, 30 * MILLI)))
        .isEqualTo(new RateLimitDecision.Allowed(new RateLimitQuota(600, 0, 1)));
    assertThat(
            CredentialRateLimiter.fromLocal(
                POLICY, new LocalBuckets.Decision.Rejected(Long.MAX_VALUE)))
        .isEqualTo(
            new RateLimitDecision.Limited(new RateLimitQuota(600, 0, 10), Duration.ofSeconds(10)));
    assertThat(CredentialRateLimiter.fromLocal(POLICY, new LocalBuckets.Decision.Full()))
        .isEqualTo(new RateLimitDecision.Unlimited());
  }

  /** O mesmo identificador de credencial em dois ambientes cai em baldes diferentes. */
  @Test
  void bucketKeyDependsOnTheEnvironment() {
    byte[] secret = new byte[32];
    new SecureRandom().nextBytes(secret);
    BucketKeys keys = new BucketKeys(secret);
    UUID credential = UUID.randomUUID();
    UUID organization = UUID.randomUUID();

    byte[] production =
        keys.credential(
            new CredentialIdentity(credential, "production", organization, null), POLICY);
    byte[] sandbox =
        keys.credential(new CredentialIdentity(credential, "sandbox", organization, null), POLICY);
    byte[] again =
        keys.credential(
            new CredentialIdentity(credential, "production", organization, null), POLICY);

    assertThat(production).hasSize(32).isNotEqualTo(sandbox).isEqualTo(again);
    assertThat(
            keys.credential(
                new CredentialIdentity(credential, "production", organization, null),
                new RateLimitPolicy(60, 60)))
        .isNotEqualTo(production);
  }

  /** O {@code Retry-After} que o montador único do 429 escreve para a espera. */
  private static String retryAfter(Duration wait) {
    DomainException refused =
        new DomainException(
            ErrorStatus.TOO_MANY_REQUESTS, RateLimitResponses.CODE, "x", List.of(), wait);
    return AccessErrorResponses.domain(new MockHttpServletRequest(), refused)
        .getHeaders()
        .getFirst(HttpHeaders.RETRY_AFTER);
  }
}
