package io.github.okeimind.audit.anchor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.lang.reflect.Method;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * O que a classe confere em qualquer modo, inclusive no local, onde os tetos da subida não valem:
 * cada duração é positiva. E as anotações da conferência diária leem as propriedades que a recusa
 * de subida confere, com os mesmos padrões da classe.
 */
class AnchorPropertiesTest {

  private static AnchorProperties bind(Map<String, String> values) {
    return new Binder(new MapConfigurationPropertySource(values))
        .bindOrCreate(AnchorProperties.PREFIX, Bindable.of(AnchorProperties.class));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "okei.audit.anchor.interval",
        "okei.audit.anchor.lock-at-most-for",
        "okei.audit.anchor.conference-interval",
        "okei.audit.anchor.conference-lock-at-most-for"
      })
  void zeroAndNegativeAreRefusedByTheClassInAnyMode(String property) {
    for (String value : List.of("0", "-1ms", "PT-1M")) {
      assertThatThrownBy(() -> bind(Map.of(property, value)))
          .satisfies(failure ->
              assertThat(NestedExceptionUtils.getMostSpecificCause(failure))
                  .hasMessage(property + " must be positive"));
    }
    assertThat(bind(Map.of(property, "P3650D"))).isNotNull();
  }

  @Test
  void theConferenceAnnotationsUseTheCheckedPropertiesAndTheDefaults() throws Exception {
    Method confer = AnchorConferenceJob.class.getMethod("confer");
    Scheduled scheduled = confer.getAnnotation(Scheduled.class);

    assertThat(scheduled.fixedDelayString())
        .isEqualTo("${okei.audit.anchor.conference-interval:P1D}");
    assertThat(scheduled.initialDelayString()).isEqualTo(scheduled.fixedDelayString());
    assertThat(confer.getAnnotation(SchedulerLock.class).lockAtMostFor())
        .isEqualTo("${okei.audit.anchor.conference-lock-at-most-for:PT1H}");
    AnchorProperties defaults = bind(Map.of());
    assertThat(defaults.conferenceInterval()).isEqualTo(Duration.ofDays(1));
    assertThat(defaults.conferenceLockAtMostFor()).isEqualTo(Duration.ofHours(1));
  }
}
