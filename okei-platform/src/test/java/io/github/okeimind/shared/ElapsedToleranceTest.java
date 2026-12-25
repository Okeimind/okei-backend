package io.github.okeimind.shared;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;

/**
 * Prazo de um controle contado de um instante gravado. O limite exato vence. Um instante até um
 * minuto no futuro vale agora, com tempo decorrido zero, e além disso conta como vencido.
 */
class ElapsedToleranceTest {

  private static final Instant NOW = Instant.parse("2026-12-23T10:07:03.500Z");
  private static final Duration LIMIT = Duration.ofHours(23);

  @Test
  void theTermEndsExactlyAtTheLimit() {
    assertThat(ClockAnomaly.elapsed(NOW.minus(LIMIT), NOW, LIMIT)).isTrue();
    assertThat(ClockAnomaly.elapsed(NOW.minus(LIMIT).plusNanos(1_000), NOW, LIMIT)).isFalse();
    assertThat(ClockAnomaly.elapsed(NOW, NOW, LIMIT)).isFalse();
  }

  @Test
  void halfASecondAheadIsNotOverdue() {
    assertThat(ClockAnomaly.elapsed(NOW.plusMillis(500), NOW, LIMIT)).isFalse();
  }

  @Test
  void exactlyOneMinuteAheadIsNotOverdue() {
    assertThat(ClockAnomaly.elapsed(NOW.plusSeconds(60), NOW, LIMIT)).isFalse();
    assertThat(ClockAnomaly.elapsed(NOW.plusSeconds(60).plusNanos(1_000), NOW, LIMIT)).isTrue();
  }

  @Test
  void twoMinutesAheadIsOverdue() {
    assertThat(ClockAnomaly.elapsed(NOW.plusSeconds(120), NOW, LIMIT)).isTrue();
    assertThat(ClockAnomaly.elapsed(NOW.plus(Duration.ofDays(30)), NOW, LIMIT)).isTrue();
  }

  /** Dentro da tolerância o tempo decorrido é zero, e não negativo. */
  @Test
  void withinTheToleranceTheElapsedTimeIsZero() {
    assertThat(ClockAnomaly.elapsed(NOW.plusMillis(500), NOW, Duration.ZERO)).isTrue();
    assertThat(ClockAnomaly.elapsed(NOW.plusMillis(500), NOW, Duration.ofNanos(1))).isFalse();
  }
}
