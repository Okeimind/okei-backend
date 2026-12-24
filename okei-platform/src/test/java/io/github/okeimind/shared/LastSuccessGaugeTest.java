package io.github.okeimind.shared;

import static org.assertj.core.api.Assertions.assertThat;

import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Instant;
import org.junit.jupiter.api.Test;

/** A série nasce no primeiro instante conhecido, e só {@code set} a faz voltar. */
class LastSuccessGaugeTest {

  private static final String NAME = "probe.last.success";
  private static final Instant AT = Instant.parse("2026-12-19T10:00:00.999999Z");

  private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
  private final LastSuccessGauge gauge =
      new LastSuccessGauge(registry, NAME, "probe", Tags.of("environment", "production"));

  @Test
  void theSeriesDoesNotExistBeforeTheFirstKnownInstant() {
    assertThat(registry.getMeters()).isEmpty();

    gauge.advance(AT);

    assertThat(registry.getMeters()).hasSize(1);
    assertThat(value()).isEqualTo(AT.getEpochSecond());
  }

  @Test
  void advanceIgnoresAnOlderInstantAndSetIfUnknownIgnoresAKnownOne() {
    gauge.setIfUnknown(AT);
    assertThat(value()).isEqualTo(AT.getEpochSecond());

    gauge.advance(AT.minusSeconds(60));
    gauge.setIfUnknown(AT.plusSeconds(60));
    assertThat(value()).isEqualTo(AT.getEpochSecond());

    gauge.advance(AT.plusSeconds(60));
    assertThat(value()).isEqualTo(AT.plusSeconds(60).getEpochSecond());

    gauge.set(AT);
    assertThat(value()).isEqualTo(AT.getEpochSecond());
    assertThat(registry.getMeters()).hasSize(1);
  }

  private double value() {
    return registry.get(NAME).tag("environment", "production").gauge().value();
  }
}
