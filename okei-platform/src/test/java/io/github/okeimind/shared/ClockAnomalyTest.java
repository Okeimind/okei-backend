package io.github.okeimind.shared;

import static org.assertj.core.api.Assertions.assertThat;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;

/** O instante só é anomalia além da tolerância de um minuto, e a contagem só leva o controle. */
class ClockAnomalyTest {

  private static final Instant NOW = Instant.parse("2026-12-19T10:00:00.500Z");

  /** A tolerância, fixa aqui: mudar a constante sem mudar o guia deixa o teste vermelho. */
  @Test
  void theToleranceIsOneMinute() {
    assertThat(ClockAnomaly.TOLERANCE).isEqualTo(Duration.ofSeconds(60));
  }

  @Test
  void theClockOfAnotherInstanceHalfASecondAheadIsNotAnAnomaly() {
    assertThat(ClockAnomaly.ahead(NOW.plusMillis(500), NOW)).isFalse();
  }

  @Test
  void exactlyOneMinuteAheadIsNotAnAnomaly() {
    assertThat(ClockAnomaly.ahead(NOW.plusSeconds(60), NOW)).isFalse();
    assertThat(ClockAnomaly.ahead(NOW.plusSeconds(60).plusNanos(1_000), NOW)).isTrue();
  }

  @Test
  void twoMinutesAheadIsAnAnomaly() {
    assertThat(ClockAnomaly.ahead(NOW.plusSeconds(120), NOW)).isTrue();
    assertThat(ClockAnomaly.ahead(NOW.plus(Duration.ofDays(30)), NOW)).isTrue();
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
