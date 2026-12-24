package io.github.okeimind.shared;

import static org.assertj.core.api.Assertions.assertThat;

import io.micrometer.core.instrument.MockClock;
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.simple.SimpleConfig;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;

/**
 * A série nasce no primeiro instante conhecido, não volta no tempo e nunca publica o futuro. O
 * relógio da aplicação e o monotônico do registro são simulados, e só o primeiro salta.
 */
class LastSuccessGaugeTest {

  private static final String NAME = "probe.last.success";
  private static final Instant AT = Instant.parse("2026-12-19T10:00:00.999999Z");
  private static final Duration JUMP = Duration.ofDays(30);

  private final MutableClock clock = new MutableClock(AT, ZoneOffset.UTC);
  private final MockClock monotonic = new MockClock();
  private final SimpleMeterRegistry registry =
      new SimpleMeterRegistry(SimpleConfig.DEFAULT, monotonic);
  private final LastSuccessGauge gauge =
      new LastSuccessGauge(registry, clock, NAME, "probe", Tags.of("environment", "production"));

  private void pass(Duration duration) {
    clock.advance(duration);
    monotonic.add(duration);
  }

  private double value() {
    return registry.get(NAME).tag("environment", "production").gauge().value();
  }

  private static double seconds(Instant instant) {
    return instant.getEpochSecond();
  }

  @Test
  void theSeriesDoesNotExistBeforeTheFirstKnownInstant() {
    assertThat(registry.getMeters()).isEmpty();
    assertThat(gauge.ahead()).isFalse();

    gauge.concluded(AT);

    assertThat(registry.getMeters()).hasSize(1);
    assertThat(value()).isEqualTo(seconds(AT));
    pass(Duration.ofDays(400));
    assertThat(value()).as("parado, a idade cresce").isEqualTo(seconds(AT));
  }

  @Test
  void anOlderInstantDoesNotMoveItBackAndAKnownOneIsNotReplacedByTheUnknownRule() {
    gauge.restoredIfUnknown(AT.minusSeconds(60));
    assertThat(value()).isEqualTo(seconds(AT.minusSeconds(60)));
    gauge.restoredIfUnknown(AT);
    assertThat(value()).isEqualTo(seconds(AT.minusSeconds(60)));

    gauge.restored(AT);
    gauge.restored(AT.minusSeconds(30));
    gauge.concluded(AT.minusSeconds(30));
    assertThat(value()).isEqualTo(seconds(AT));
    assertThat(registry.getMeters()).hasSize(1);
  }

  @Test
  void aRecordedInstantInTheFutureIsIgnored() {
    gauge.restored(AT.plusSeconds(60).plusNanos(1_000));
    gauge.restoredIfUnknown(AT.plus(JUMP));
    assertThat(registry.getMeters()).isEmpty();

    gauge.restored(AT);
    gauge.restored(AT.plus(JUMP));
    assertThat(value()).isEqualTo(seconds(AT));
  }

  /** Até um minuto à frente, o instante gravado por outra instância vale agora, nunca o futuro. */
  @Test
  void aRecordedInstantWithinTheToleranceCountsAsNow() {
    gauge.restored(AT.plusSeconds(60));
    assertThat(gauge.ahead()).isFalse();
    assertThat(value()).isEqualTo(seconds(AT));

    pass(Duration.ofSeconds(30));
    assertThat(value()).isEqualTo(seconds(AT.plusSeconds(30)));
    pass(Duration.ofHours(1));
    assertThat(value()).as("a idade cresce").isEqualTo(seconds(AT.plusSeconds(60)));
  }

  /**
   * Conclusão com o relógio 30 dias adiantado, corrigido depois: o valor é o instante verdadeiro
   * dela, inclusive depois que a data errada passa, e a conclusão seguinte o faz andar.
   */
  @Test
  void aConclusionStampedAheadShowsItsTrueAgeOnceTheClockIsCorrected() {
    clock.advance(JUMP);
    gauge.concluded(clock.instant());
    pass(Duration.ofHours(1));
    clock.advance(JUMP.negated());
    Instant truth = AT;
    assertThat(gauge.ahead()).isTrue();
    assertThat(value()).isEqualTo(seconds(truth));

    pass(Duration.ofHours(5));
    assertThat(value()).as("a idade cresce").isEqualTo(seconds(truth));
    pass(JUMP);
    assertThat(gauge.ahead()).isFalse();
    assertThat(value()).as("a data errada já passou").isEqualTo(seconds(truth));

    gauge.concluded(clock.instant());
    assertThat(value()).as("volta a andar").isEqualTo(seconds(clock.instant()));
  }

  /** A conclusão logo depois da correção também conta, embora a data dela seja anterior. */
  @Test
  void theNextConclusionAfterTheCorrectionCounts() {
    clock.advance(JUMP);
    gauge.concluded(clock.instant());
    clock.advance(JUMP.negated());
    pass(Duration.ofMinutes(1));

    gauge.concluded(clock.instant());

    assertThat(gauge.ahead()).isFalse();
    assertThat(value()).isEqualTo(seconds(clock.instant()));
    pass(Duration.ofHours(1));
    assertThat(value()).isEqualTo(seconds(clock.instant().minus(Duration.ofHours(1))));
  }

  /** Um recuo pequeno do relógio, dentro da tolerância, também não publica o futuro. */
  @Test
  void aSmallStepBackIsCappedAtNow() {
    gauge.concluded(AT);
    clock.advance(Duration.ofSeconds(-30));
    assertThat(value()).isEqualTo(seconds(AT.minusSeconds(30)));
  }
}
