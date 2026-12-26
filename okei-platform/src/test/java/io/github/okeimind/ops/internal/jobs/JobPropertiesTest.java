package io.github.okeimind.ops.internal.jobs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.BindException;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

class JobPropertiesTest {

  @Test
  void defaultsApplyWhenNothingIsConfigured() {
    JobProperties properties = bind(Map.of());

    assertThat(properties.enabled()).isFalse();
    assertThat(properties.lease()).isEqualTo(Duration.ofMinutes(5));
    assertThat(properties.batchSize()).isEqualTo(10);
    assertThat(properties.pollInterval()).isEqualTo(Duration.ofSeconds(1));
    assertThat(properties.releaseReserve()).isEqualTo(Duration.ofSeconds(5));
    assertThat(properties.backoffBase()).isEqualTo(Duration.ofSeconds(10));
    assertThat(properties.backoffMax()).isEqualTo(Duration.ofHours(1));
    assertThat(properties.backoffJitter()).isEqualTo(0.2);
    assertThat(properties.maxAttempts()).isEqualTo(8);
  }

  @Test
  void theReleaseReserveIsConfigurable() {
    assertThat(bind(Map.of("okei.jobs.release-reserve", "8s")).releaseReserve())
        .isEqualTo(Duration.ofSeconds(8));
  }

  @Test
  void refusesValuesOutsideTheirRange() {
    List<Map<String, String>> invalidValues =
        List.of(
            Map.of("okei.jobs.lease", "0s"),
            Map.of("okei.jobs.lease", "2d"),
            Map.of("okei.jobs.batch-size", "0"),
            Map.of("okei.jobs.batch-size", "1001"),
            Map.of("okei.jobs.backoff-max", "1s"),
            Map.of("okei.jobs.backoff-max", "PT24H0.001S"),
            Map.of("okei.jobs.backoff-max", "2d"),
            Map.of("okei.jobs.backoff-base", "PT0.0005S"),
            Map.of("okei.jobs.backoff-jitter", "1.5"),
            Map.of("okei.jobs.max-attempts", "0"));
    for (Map<String, String> invalid : invalidValues) {
      assertThatThrownBy(() -> bind(invalid))
          .as(invalid.toString())
          .isInstanceOf(BindException.class)
          .rootCause()
          .isInstanceOf(IllegalArgumentException.class);
    }
  }

  @Test
  void acceptsABackoffCeilingOfExactlyOneDay() {
    JobProperties properties = bind(Map.of("okei.jobs.backoff-max", "1d"));

    assertThat(properties.backoffMax()).isEqualTo(Duration.ofDays(1));
  }

  private static JobProperties bind(Map<String, String> values) {
    return new Binder(new MapConfigurationPropertySource(values))
        .bindOrCreate("okei.jobs", JobProperties.class);
  }
}
