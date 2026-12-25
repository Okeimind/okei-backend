package io.github.okeimind;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.shared.ControlRuns;
import io.github.okeimind.shared.ControlStartupRun;
import io.github.okeimind.shared.FakeControlRuns;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.boot.convert.ApplicationConversionService;
import org.springframework.mock.env.MockEnvironment;

/** O intervalo da repetição da rodada da subida: padrão, leitura, piso e teto. */
class ControlStartupConfigTest {

  private static final String PROPERTY = "okei.security.control.startup-retry-interval";

  private static Duration configured(String value) {
    MockEnvironment environment = new MockEnvironment();
    environment.setConversionService(new ApplicationConversionService());
    if (!value.isEmpty()) {
      environment.setProperty(PROPERTY, value);
    }
    return ControlStartupRun.retryInterval(environment);
  }

  @Test
  void theDefaultIsFifteenMinutesAndThePropertyChangesIt() {
    assertThat(configured("")).isEqualTo(Duration.ofMinutes(15));
    assertThat(configured("30m")).isEqualTo(Duration.ofMinutes(30));
    assertThat(configured("PT1M30S")).isEqualTo(Duration.ofSeconds(90));
  }

  private static void start(String environment, String value) {
    new WorkerStartupCheck(
            new DefaultListableBeanFactory(),
            new MockEnvironment()
                .withProperty("okei.environment", environment)
                .withProperty(PROPERTY, value))
        .postProcessBeanFactory(new DefaultListableBeanFactory());
  }

  @ParameterizedTest
  @CsvSource({"1m, 59999ms", "1h, 3600001ms"})
  void outsideTheLocalModeTheLimitsAreOneMinuteAndOneHour(String exact, String beyond) {
    start("production", exact);
    assertThatThrownBy(() -> start("production", beyond))
        .isExactlyInstanceOf(IllegalStateException.class)
        .hasMessageStartingWith("Refusing to start: " + PROPERTY + " must be between PT1M and PT1H")
        .hasMessageNotContaining(beyond.replace("ms", ""));
  }

  /** No modo local não há piso, mas zero repetiria sem parar. */
  @ParameterizedTest
  @ValueSource(strings = {"PT0S", "PT-1M"})
  void aRepetitionWithoutAPauseIsRefusedInAnyMode(Duration retry) {
    assertThatThrownBy(() ->
            new ControlStartupRun(
                FakeControlRuns.empty().runs(),
                ControlRuns.Control.DESTRUCTION_VERIFIER,
                List.of(ControlRuns.ALL),
                () -> Duration.ofDays(1),
                retry,
                (environment, known) -> {}))
        .isExactlyInstanceOf(IllegalArgumentException.class)
        .hasMessage(PROPERTY + " must be positive");
  }
}
