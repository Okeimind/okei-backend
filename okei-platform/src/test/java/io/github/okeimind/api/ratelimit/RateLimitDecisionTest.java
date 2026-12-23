package io.github.okeimind.api.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.bucket4j.ConsumptionProbe;
import io.github.okeimind.api.error.AccessErrorResponses;
import io.github.okeimind.shared.DomainException;
import io.github.okeimind.shared.ErrorStatus;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.web.MockHttpServletRequest;

/**
 * Decisão e cota a partir do resultado do balde: fichas restantes, segundos até a próxima ficha e o
 * {@code Retry-After} do 429, inteiro, arredondado para cima, entre 1 segundo e a janela completa
 * do balde, mesmo com valor absurdo vindo do armazenamento.
 */
class RateLimitDecisionTest {

  private static final RateLimitPolicy POLICY = RateLimitPolicy.DEFAULT;
  private static final long MILLI = Duration.ofMillis(1).toNanos();

  @Test
  void consumedWithTokensLeftHasNoWait() {
    RateLimitDecision decision =
        CredentialRateLimiter.decide(POLICY, ConsumptionProbe.consumed(42, 5_800 * MILLI));

    assertThat(decision).isEqualTo(new RateLimitDecision.Allowed(new RateLimitQuota(600, 42, 0)));
  }

  @Test
  void lastTokenWaitsForTheNextOneRoundedUp() {
    // Vazio depois do consumo: cheio em 9,9 s mais a espera da próxima ficha (40 ms).
    RateLimitDecision decision =
        CredentialRateLimiter.decide(POLICY, ConsumptionProbe.consumed(0, 9_940 * MILLI));

    assertThat(decision).isEqualTo(new RateLimitDecision.Allowed(new RateLimitQuota(600, 0, 1)));
  }

  @Test
  void refusedWaitsForOneTokenRoundedUp() {
    RateLimitDecision decision =
        CredentialRateLimiter.decide(
            POLICY, ConsumptionProbe.rejected(0, 100 * MILLI, 10_000 * MILLI));

    assertThat(decision)
        .isEqualTo(
            new RateLimitDecision.Limited(new RateLimitQuota(600, 0, 1), Duration.ofMillis(100)));
    assertThat(retryAfter(((RateLimitDecision.Limited) decision).retryAfter())).isEqualTo("1");
  }

  @Test
  void absurdWaitFromTheStoreIsCappedAtTheFullWindow() {
    RateLimitDecision decision =
        CredentialRateLimiter.decide(
            POLICY, ConsumptionProbe.rejected(0, Long.MAX_VALUE, Long.MAX_VALUE));

    RateLimitDecision.Limited limited = (RateLimitDecision.Limited) decision;
    assertThat(limited.retryAfter()).isEqualTo(POLICY.window()).isEqualTo(Duration.ofSeconds(10));
    assertThat(limited.quota().resetSeconds()).isEqualTo(10);
    assertThat(retryAfter(limited.retryAfter())).isEqualTo("10");
  }

  @Test
  void zeroOrNegativeWaitFromTheStoreStillWaitsOneSecond() {
    for (long wait : List.of(0L, -5L)) {
      RateLimitDecision.Limited limited =
          (RateLimitDecision.Limited)
              CredentialRateLimiter.decide(POLICY, ConsumptionProbe.rejected(-3, wait, wait));

      assertThat(limited.retryAfter()).isPositive();
      assertThat(retryAfter(limited.retryAfter())).isEqualTo("1");
      assertThat(limited.quota()).isEqualTo(new RateLimitQuota(600, 0, 1));
    }
  }

  @Test
  void windowOfTheFloorPolicyIsOneMinute() {
    RateLimitDecision.Limited limited =
        (RateLimitDecision.Limited)
            CredentialRateLimiter.decide(
                new RateLimitPolicy(60, 60), ConsumptionProbe.rejected(0, Long.MAX_VALUE, 0));

    assertThat(retryAfter(limited.retryAfter())).isEqualTo("60");
    assertThat(limited.quota().limitPerMinute()).isEqualTo(60);
  }

  /** O {@code Retry-After} que o montador único do 429 escreve para a espera. */
  private static String retryAfter(Duration wait) {
    DomainException refused =
        new DomainException(
            ErrorStatus.TOO_MANY_REQUESTS, RateLimitFilter.CODE, "x", List.of(), wait);
    return AccessErrorResponses.domain(new MockHttpServletRequest(), refused)
        .getHeaders()
        .getFirst(HttpHeaders.RETRY_AFTER);
  }
}
