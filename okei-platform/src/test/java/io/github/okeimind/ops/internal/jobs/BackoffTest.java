package io.github.okeimind.ops.internal.jobs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import org.junit.jupiter.api.Test;

class BackoffTest {

  private static final Duration BASE = Duration.ofSeconds(10);
  private static final Duration MAX = Duration.ofMinutes(5);

  @Test
  void doublesAfterEachFailureUpToTheCeiling() {
    Backoff backoff = new Backoff(BASE, MAX, 0.0, () -> 0.99);

    assertThat(backoff.after(1)).isEqualTo(Duration.ofSeconds(10));
    assertThat(backoff.after(2)).isEqualTo(Duration.ofSeconds(20));
    assertThat(backoff.after(3)).isEqualTo(Duration.ofSeconds(40));
    assertThat(backoff.after(5)).isEqualTo(Duration.ofSeconds(160));
    assertThat(backoff.after(6)).isEqualTo(MAX);
    assertThat(backoff.after(1_000)).isEqualTo(MAX);
  }

  @Test
  void jitterOnlyShortensTheWaitWithinItsFraction() {
    assertThat(new Backoff(BASE, MAX, 0.2, () -> 0.0).after(2)).isEqualTo(Duration.ofSeconds(20));
    assertThat(new Backoff(BASE, MAX, 0.2, () -> 0.5).after(2)).isEqualTo(Duration.ofSeconds(18));
    assertThat(new Backoff(BASE, MAX, 0.2, () -> 0.999_999).after(2))
        .isGreaterThan(Duration.ofSeconds(16));
  }

  @Test
  void attemptsStartAtOne() {
    Backoff backoff = new Backoff(BASE, MAX, 0.0, () -> 0.0);

    assertThatThrownBy(() -> backoff.after(0)).isInstanceOf(IllegalArgumentException.class);
  }
}
