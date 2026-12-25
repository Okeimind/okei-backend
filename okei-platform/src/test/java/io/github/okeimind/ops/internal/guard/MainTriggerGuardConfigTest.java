package io.github.okeimind.ops.internal.guard;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.WorkerStartupConfiguration;
import io.github.okeimind.shared.MutableClock;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import javax.sql.DataSource;
import net.javacrumbs.shedlock.core.LockProvider;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.context.annotation.ImportCandidates;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Onde a conferência existe, a cadência, a trava e os limites da propriedade. A subida e a trava
 * com o banco estão no teste com contêiner.
 */
class MainTriggerGuardConfigTest {

  private static final String INTERVAL = "okei.main-trigger-guard.interval";

  private static Clock clock() {
    return new MutableClock(Instant.parse("2026-12-24T10:00:00.500Z"), ZoneOffset.UTC);
  }

  /** No modo local, para a falta da WORM não parar o contexto. */
  private static ApplicationContextRunner role(String profile) {
    return new ApplicationContextRunner()
        .withUserConfiguration(WorkerStartupConfiguration.class)
        .withInitializer(context -> context.getEnvironment().setActiveProfiles(profile, "test"))
        .withPropertyValues("okei.environment=test")
        .withBean(Clock.class, MainTriggerGuardConfigTest::clock);
  }

  private static ApplicationContextRunner withDatabase(String profile) {
    return role(profile)
        .withBean(DataSource.class, () -> Mockito.mock(DataSource.class))
        .withBean(LockProvider.class, () -> Mockito.mock(LockProvider.class));
  }

  @ParameterizedTest
  @ValueSource(strings = {"worker", "api", "seal", "validator"})
  void theGuardExistsOnlyInTheWorker(String profile) {
    withDatabase(profile)
        .run(context -> {
          assertThat(context).hasNotFailed();
          int expected = profile.equals("worker") ? 1 : 0;
          assertThat(context.getBeansOfType(MainTriggerGuard.class)).hasSize(expected);
          assertThat(context.getBeansOfType(MainTriggerGuardJob.class)).hasSize(expected);
        });
  }

  /** Sem a trava do cluster ou sem o banco não há conferência agendada. */
  @Test
  void withoutTheLockProviderOrTheDatabaseThereIsNoGuard() {
    role("worker")
        .withBean(DataSource.class, () -> Mockito.mock(DataSource.class))
        .run(context -> assertThat(context).doesNotHaveBean(MainTriggerGuardJob.class));
    role("worker")
        .withBean(LockProvider.class, () -> Mockito.mock(LockProvider.class))
        .run(context -> assertThat(context).doesNotHaveBean(MainTriggerGuardJob.class));
  }

  @AutoConfiguration
  static class LateDatabase {
    @Bean
    DataSource dataSource() {
      return Mockito.mock(DataSource.class);
    }

    @Bean
    LockProvider lockProvider() {
      return Mockito.mock(LockProvider.class);
    }
  }

  @Import(WorkerStartupConfiguration.class)
  @ImportAutoConfiguration(LateDatabase.class)
  static class WithAutoConfiguration {}

  /** O banco e a trava vêm de configurações automáticas, lidas antes da condição daqui. */
  @Test
  void theGuardIsReadAfterTheAutoConfigurations() {
    new ApplicationContextRunner()
        .withUserConfiguration(WithAutoConfiguration.class)
        .withInitializer(context -> context.getEnvironment().setActiveProfiles("worker", "test"))
        .withPropertyValues("okei.environment=test")
        .withBean(Clock.class, MainTriggerGuardConfigTest::clock)
        .run(context -> assertThat(context).hasSingleBean(MainTriggerGuardJob.class));
  }

  /** Fora da lista que {@code spring.autoconfigure.exclude} alcança, e fora da varredura. */
  @Test
  void theGuardIsNotAnAutoConfigurationNorAScannedComponent() {
    assertThat(
            ImportCandidates.load(AutoConfiguration.class, getClass().getClassLoader())
                .getCandidates())
        .isNotEmpty()
        .noneMatch(name -> name.startsWith(MainTriggerGuard.class.getPackageName()));
    assertThat(
            AnnotatedElementUtils.hasAnnotation(
                MainTriggerGuardConfiguration.class, Component.class))
        .isFalse();
  }

  /** Sem espera inicial, a primeira rodada sai na subida; depois, a cada intervalo. */
  @Test
  void theCheckRunsAtStartupAndThenOnceADayByDefault() throws Exception {
    Scheduled scheduled =
        MainTriggerGuardJob.class.getMethod("verify").getAnnotation(Scheduled.class);

    assertThat(scheduled.fixedDelayString()).isEqualTo("${" + INTERVAL + ":PT24H}");
    assertThat(scheduled.initialDelay()).isNegative();
    assertThat(scheduled.initialDelayString()).isEmpty();
    assertThat(scheduled.cron()).isEmpty();
  }

  /** O proxy da trava precisa da classe e do método abertos. */
  @Test
  void theCheckHoldsTheClusterLock() throws Exception {
    Method verify = MainTriggerGuardJob.class.getMethod("verify");
    SchedulerLock lock = verify.getAnnotation(SchedulerLock.class);

    assertThat(lock).isNotNull();
    assertThat(lock.name()).isEqualTo("main-trigger-guard");
    assertThat(lock.lockAtMostFor()).isEqualTo("PT10M");
    assertThat(List.of(MainTriggerGuardJob.class.getModifiers(), verify.getModifiers()))
        .noneMatch(Modifier::isFinal);
  }

  private static ApplicationContextRunner startupCheck(String environment, String... profiles) {
    return new ApplicationContextRunner()
        .withUserConfiguration(WorkerStartupConfiguration.class)
        .withInitializer(context -> context.getEnvironment().setActiveProfiles(profiles))
        .withPropertyValues("okei.environment=" + environment)
        .withBean(Clock.class, MainTriggerGuardConfigTest::clock);
  }

  @ParameterizedTest
  @ValueSource(strings = {"3599999ms", "86400001ms", "P3650D", "0", "-1", "", "never"})
  void anIntervalOutsideTheLimitsRefusesTheStartOutsideTheLocalMode(String interval) {
    startupCheck("production", "worker")
        .withPropertyValues(INTERVAL + "=" + interval)
        .run(context ->
            assertThat(NestedExceptionUtils.getMostSpecificCause(context.getStartupFailure()))
                .isExactlyInstanceOf(IllegalStateException.class)
                .hasMessageStartingWith(
                    "Refusing to start: " + INTERVAL + " must be between PT1H and PT24H"));
    startupCheck("test", "worker", "test")
        .withPropertyValues(INTERVAL + "=" + interval)
        .run(context -> assertThat(context).hasNotFailed());
  }

  /** O sinal de que o valor passou é a recusa seguinte, por falta da WORM neste contexto. */
  @ParameterizedTest
  @ValueSource(strings = {"1h", "PT24H", "1d", MainTriggerGuardJob.DEFAULT_INTERVAL})
  void anIntervalWithinTheLimitsPasses(String interval) {
    startupCheck("production", "worker")
        .withPropertyValues(INTERVAL + "=" + interval)
        .run(context ->
            assertThat(NestedExceptionUtils.getMostSpecificCause(context.getStartupFailure()))
                .hasMessageContaining("needs a WormPort outside the local mode"));
  }
}
