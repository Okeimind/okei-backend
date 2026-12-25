package io.github.okeimind.iam.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import io.github.okeimind.iam.ApiKeyAuthenticator;
import io.github.okeimind.iam.LastUsedWriter;
import io.github.okeimind.iam.RequestActor;
import io.github.okeimind.tenancy.TenantContext;
import io.github.okeimind.tenancy.TenantScope;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.convert.ApplicationConversionService;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.web.server.context.WebServerApplicationContext;

/** Intervalo aceito, gravação periódica e no desligamento, e em que papel o agendador existe. */
class LastUsedFlusherTest {

  private static final Instant NOW = Instant.parse("2026-05-04T10:00:00Z");
  private static final Duration DEADLINE = Duration.ofSeconds(10);
  private static final Duration LONG = Duration.ofMinutes(15);

  private static LastUsedAccumulator accumulator(LastUsedWriter writer) {
    LastUsedAccumulator accumulator = new LastUsedAccumulator(writer, new SimpleMeterRegistry());
    accumulator.authenticated(
        new RequestActor(
            UUID.randomUUID(),
            TenantScope.org("sandbox", UUID.randomUUID()),
            null,
            Set.of("envelopes:read")),
        NOW);
    return accumulator;
  }

  @ParameterizedTest
  @ValueSource(strings = {"PT0S", "PT-1S", "PT15M0.001S", "PT1H"})
  void anIntervalOutsideTheLimitsIsRefused(Duration interval) {
    assertThatThrownBy(
            () -> new LastUsedFlusher(accumulator((scope, id, at) -> true), interval, DEADLINE))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("okei.iam.last-used.flush-interval must be positive and at most 15 minutes");
  }

  @Test
  void itWritesAtEachInterval() throws InterruptedException {
    CountDownLatch written = new CountDownLatch(1);
    LastUsedFlusher flusher =
        new LastUsedFlusher(
            accumulator((scope, id, at) -> {
              written.countDown();
              return true;
            }),
            Duration.ofMillis(5),
            DEADLINE);
    flusher.start();
    try {
      assertThat(written.await(10, TimeUnit.SECONDS)).isTrue();
    } finally {
      flusher.stop();
    }
  }

  @Test
  void theOrderlyShutdownWritesWhatIsPending() {
    AtomicInteger writes = new AtomicInteger();
    LastUsedFlusher flusher =
        new LastUsedFlusher(
            accumulator((scope, id, at) -> writes.incrementAndGet() > 0), LONG, DEADLINE);
    flusher.start();
    assertThat(flusher.isRunning()).isTrue();

    flusher.stop();

    assertThat(writes).hasValue(1);
    assertThat(flusher.isRunning()).isFalse();
  }

  @Test
  void theShutdownDoesNotWaitBeyondTheDeadline() {
    CountDownLatch never = new CountDownLatch(1);
    LastUsedFlusher flusher =
        new LastUsedFlusher(
            accumulator((scope, id, at) -> {
              try {
                return never.await(60, TimeUnit.SECONDS);
              } catch (InterruptedException e) {
                return false;
              }
            }),
            LONG,
            Duration.ofMillis(100));
    flusher.start();

    long start = System.nanoTime();
    flusher.stop();

    assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(30));
  }

  /** Fase menor para depois: o servidor web já atendeu o que estava em curso. */
  @Test
  void itStopsAfterTheWebServer() {
    assertThat(LastUsedFlusher.PHASE)
        .isLessThan(WebServerApplicationContext.START_STOP_LIFECYCLE_PHASE)
        .isLessThan(WebServerApplicationContext.GRACEFUL_SHUTDOWN_PHASE);
  }

  // Montagem

  private static ApplicationContextRunner application(String profile) {
    return new ApplicationContextRunner()
        // Como o SpringApplication faz: é o que lê "5m" como duração.
        .withInitializer(context ->
            context
                .getBeanFactory()
                .setConversionService(ApplicationConversionService.getSharedInstance()))
        .withPropertyValues("spring.profiles.active=" + profile)
        .withBean(DataSource.class, () -> mock(DataSource.class))
        .withBean(TenantContext.class, () -> mock(TenantContext.class))
        .withBean(Clock.class, Clock::systemUTC)
        .withConfiguration(AutoConfigurations.of(IamAutoConfiguration.class));
  }

  @Test
  void onlyTheApiRoleKeepsTheLastUse() {
    application("api")
        .run(context -> {
          assertThat(context).hasNotFailed().hasSingleBean(ApiKeyAuthenticator.class);
          assertThat(context.getBean(LastUsedFlusher.class).isRunning()).isTrue();
        });
    application("worker")
        .run(context ->
            assertThat(context)
                .hasNotFailed()
                .hasSingleBean(ApiKeyAuthenticator.class)
                .doesNotHaveBean(LastUsedAccumulator.class)
                .doesNotHaveBean(LastUsedFlusher.class));
  }

  @Test
  void theApplicationRefusesToStartWithAnIntervalAboveTheLimit() {
    application("api")
        .withPropertyValues("okei.iam.last-used.flush-interval=16m")
        .run(context ->
            assertThat(context.getStartupFailure())
                .rootCause()
                .hasMessage(
                    "okei.iam.last-used.flush-interval must be positive and at most 15 minutes"));
    application("api")
        .withPropertyValues("okei.iam.last-used.flush-interval=15m")
        .run(context -> assertThat(context).hasNotFailed());
  }
}
