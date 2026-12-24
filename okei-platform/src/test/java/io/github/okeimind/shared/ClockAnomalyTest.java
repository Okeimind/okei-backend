package io.github.okeimind.shared;

import static org.assertj.core.api.Assertions.assertThat;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;

/** O prazo vence no limite exato e com o instante no futuro, e a anomalia só leva o controle. */
class ClockAnomalyTest {

  private static final Instant NOW = Instant.parse("2026-12-19T10:00:00.500Z");
  private static final Duration LIMIT = Duration.ofHours(23);

  @Test
  void aNegativeElapsedTimeCountsAsExpired() {
    assertThat(ClockAnomaly.elapsed(NOW.minus(LIMIT), NOW, LIMIT)).isTrue();
    assertThat(ClockAnomaly.elapsed(NOW.minus(LIMIT).plusNanos(1_000), NOW, LIMIT)).isFalse();
    assertThat(ClockAnomaly.elapsed(NOW, NOW, LIMIT)).isFalse();
    assertThat(ClockAnomaly.elapsed(NOW.plusNanos(1_000), NOW, LIMIT)).isTrue();
    assertThat(ClockAnomaly.elapsed(NOW.plus(Duration.ofDays(30)), NOW, LIMIT)).isTrue();
  }

  @Test
  void theCounterStartsAtZeroAndHasOnlyTheControlTag() {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    ClockAnomaly anomaly = new ClockAnomaly(registry, "probe");
    assertThat(registry.getMeters())
        .extracting(meter -> meter.getId().getName() + meter.getId().getTags())
        .containsExactly("okei.security.control.clock.anomaly[tag(control=probe)]");
    assertThat(registry.get(ClockAnomaly.METRIC).counter().count()).isZero();

    anomaly.record();

    assertThat(registry.get(ClockAnomaly.METRIC).counter().count()).isEqualTo(1);
  }
}
