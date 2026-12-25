package io.github.okeimind.notifications.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.github.okeimind.notifications.NotificationChannel;
import io.github.okeimind.notifications.NotificationContentSource;
import io.github.okeimind.notifications.NotificationPort;
import io.github.okeimind.notifications.NotificationType;
import io.github.okeimind.notifications.PreparedNotification;
import io.github.okeimind.notifications.RecordedNotification;
import io.github.okeimind.notifications.adapters.sink.Sinks;
import io.github.okeimind.ops.Job;
import io.github.okeimind.ops.TypedJobHandler;
import io.github.okeimind.shared.UuidV7Generator;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tag;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.util.List;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/** O aviso e o gauge do papel que envia, com e sem o tratador. */
class NotificationHandlerRegistrationTest {

  private static final String GAUGE = "okei.notifications.handler.registered";

  private final Logger logger = (Logger) LoggerFactory.getLogger(SendHandlerStatus.class);
  private final ListAppender<ILoggingEvent> events = new ListAppender<>();

  @BeforeEach
  void capture() {
    events.start();
    logger.addAppender(events);
  }

  @AfterEach
  void release() {
    logger.detachAppender(events);
  }

  private static ApplicationContextRunner role(String profile) {
    return new ApplicationContextRunner()
        .withPropertyValues("spring.profiles.active=" + profile)
        .withBean(Clock.class, Clock::systemUTC)
        .withBean(UuidV7Generator.class, () -> new UuidV7Generator(Clock.systemUTC()))
        .withBean(DataSource.class, () -> mock(DataSource.class))
        .withBean(MeterRegistry.class, SimpleMeterRegistry::new)
        .withConfiguration(AutoConfigurations.of(NotificationSendAutoConfiguration.class));
  }

  private static ApplicationContextRunner withPorts(ApplicationContextRunner runner) {
    return runner
        .withBean("email", NotificationPort.class, () -> Sinks.local(NotificationChannel.EMAIL, 9))
        .withBean("sms", NotificationPort.class, () -> Sinks.local(NotificationChannel.SMS, 9));
  }

  private static ApplicationContextRunner withSource(ApplicationContextRunner runner) {
    return runner.withBean(NotificationContentSource.class, UnusedSource::new);
  }

  @Test
  void workerWithoutTheContentSourceWarnsAndTheGaugeIsZero() {
    warnsThatIsMissing(withPorts(role("worker")), "content source");
  }

  @Test
  void workerWithoutThePortWarnsAndTheGaugeIsZero() {
    warnsThatIsMissing(withSource(role("worker")), "notification port");
  }

  @Test
  void workerWithoutBothNamesBoth() {
    warnsThatIsMissing(role("worker"), "notification port, content source");
  }

  private void warnsThatIsMissing(ApplicationContextRunner runner, String missing) {
    runner.run(started -> {
      assertThat(started).hasNotFailed().doesNotHaveBean(TypedJobHandler.class);
      assertThat(events.list)
          .singleElement()
          .satisfies(event -> {
            assertThat(event.getLevel()).isEqualTo(Level.WARN);
            assertThat(event.getFormattedMessage())
                .isEqualTo(
                    "no handler for job type notifications.send_otp, its jobs stay in the queue;"
                        + " missing: "
                        + missing);
          });
      assertThat(gauge(started.getBean(MeterRegistry.class))).isZero();
    });
  }

  @Test
  void workerWithBothHasTheHandlerNoWarningAndTheGaugeIsOne() {
    withSource(withPorts(role("worker")))
        .run(started -> {
          assertThat(started).hasNotFailed().hasSingleBean(TypedJobHandler.class);
          assertThat(started.getBean(TypedJobHandler.class).type())
              .isEqualTo("notifications.send_otp");
          assertThat(events.list).isEmpty();
          assertThat(gauge(started.getBean(MeterRegistry.class))).isEqualTo(1);
        });
  }

  @ParameterizedTest
  @ValueSource(strings = {"api", "validator", "seal"})
  void theOtherRolesHaveNeitherTheHandlerNorTheWarningNorTheGauge(String role) {
    withSource(withPorts(role(role)))
        .run(started -> {
          assertThat(started).hasNotFailed().doesNotHaveBean(TypedJobHandler.class);
          assertThat(events.list).isEmpty();
          assertThat(started.getBean(MeterRegistry.class).find(GAUGE).gauge()).isNull();
        });
  }

  @Test
  void aChannelWithoutAPortRefusesToStart() {
    withSource(role("worker"))
        .withBean("email", NotificationPort.class, () -> Sinks.local(NotificationChannel.EMAIL, 9))
        .run(started ->
            assertThat(started.getStartupFailure())
                .hasRootCauseMessage("no notification port for channel sms"));
  }

  private static double gauge(MeterRegistry registry) {
    var gauge = registry.get(GAUGE).gauge();
    assertThat(gauge.getId().getTags()).isEqualTo(List.<Tag>of());
    return gauge.value();
  }

  private static final class UnusedSource implements NotificationContentSource {

    @Override
    public NotificationType type() {
      return NotificationType.OTP;
    }

    @Override
    public int maxAttempts() {
      return 1;
    }

    @Override
    public PreparedNotification prepare(Job job) {
      throw new AssertionError("not called");
    }

    @Override
    public void recorded(Job job, RecordedNotification notification) {
      throw new AssertionError("not called");
    }
  }
}
