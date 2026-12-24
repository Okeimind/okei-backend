package io.github.okeimind.shared;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** O tempo que falta para a primeira rodada, com o decorrido já medido pelo banco. */
class ControlStartupRunTest {

  private static final Instant ANY = Instant.parse("2026-12-24T03:00:00Z");

  @Test
  void withoutAConclusionTheFirstRunIsNow() {
    assertThat(ControlStartupRun.remaining(Optional.empty(), Duration.ofDays(1)))
        .isEqualTo(Duration.ZERO);
  }

  @ParameterizedTest
  @CsvSource({
    "PT1H, PT23H",
    "PT20H, PT4H",
    "PT23H59M59.999S, PT0.001S",
    "PT24H, PT0S",
    "PT26H, PT0S",
    "PT720H, PT0S",
    // Até 1 minuto no futuro vale agora; além disso o instante está errado e conta como vencido
    "PT-1M, PT24H",
    "PT-1M-0.001S, PT0S",
    "PT-720H, PT0S"
  })
  void theFirstRunWaitsForTheRestOfTheIntervalAndNeverANegativeTime(
      Duration elapsed, Duration expected) {
    assertThat(
            ControlStartupRun.remaining(
                Optional.of(new ControlRuns.Conclusion(ANY, elapsed)), Duration.ofDays(1)))
        .isEqualTo(expected);
  }
}
