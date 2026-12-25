package io.github.okeimind.privacy.internal.keys;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.WorkerStartupConfiguration;
import io.github.okeimind.shared.MutableClock;
import java.lang.reflect.Method;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Os dois {@code cron} do keystore: as anotações leem as mesmas propriedades que a recusa de subida
 * confere, em UTC, e os padrões delas estão dentro dos limites. O contexto do teste não tem {@code
 * WormPort}; a recusa por falta dela é o sinal de que o {@code cron} passou pela conferência, que
 * roda antes.
 */
class KeyMaintenanceSchedulesTest {

  private static ApplicationContextRunner worker(String environment, String... profiles) {
    return new ApplicationContextRunner()
        .withUserConfiguration(WorkerStartupConfiguration.class)
        .withInitializer(context -> context.getEnvironment().setActiveProfiles(profiles))
        .withPropertyValues("okei.environment=" + environment)
        .withBean(
            Clock.class,
            () -> new MutableClock(Instant.parse("2026-12-13T10:07:03.500Z"), ZoneOffset.UTC));
  }

  @Test
  void annotationsReadTheCheckedPropertiesInUtc() throws Exception {
    Scheduled rewrite =
        KeyMaintenanceSchedules.class.getMethod("rewriteSignerKeys").getAnnotation(Scheduled.class);
    Scheduled verifier =
        KeyMaintenanceSchedules.class
            .getMethod("verifyDestructions")
            .getAnnotation(Scheduled.class);

    assertThat(rewrite.cron()).isEqualTo("${okei.keystore.rewrite.cron:0 */15 * * * *}");
    assertThat(verifier.cron()).isEqualTo("${okei.privacy.destruction-verifier.cron:0 30 3 * * *}");
    assertThat(rewrite.zone()).isEqualTo("UTC");
    assertThat(verifier.zone()).isEqualTo("UTC");
  }

  /** A rodada da subida e a agendada do verificador pegam a mesma trava, com o mesmo prazo. */
  @Test
  void theVerifierHoldsTheSameLockForThirtyMinutesOnBothPaths() throws Exception {
    for (Method path :
        List.of(
            KeyMaintenanceSchedules.class.getMethod("verifyDestructions"),
            KeyMaintenanceSchedules.class.getMethod(
                "verifyDestructionsAtStartup", Instant.class))) {
      SchedulerLock lock = path.getAnnotation(SchedulerLock.class);
      assertThat(lock.name()).as(path.getName()).isEqualTo("destruction-verifier");
      assertThat(lock.lockAtMostFor()).as(path.getName()).isEqualTo("PT30M");
    }
  }

  /** Os padrões da nova tentativa e do prazo da trava, no código, passam pela conferência. */
  @Test
  void theDefaultsOfTheRewriteAreWithinTheLimits() {
    worker("production", "worker")
        .withPropertyValues(
            "okei.keystore.rewrite.retry-interval=" + KeystoreRewrite.DEFAULT_RETRY_INTERVAL,
            "okei.keystore.rewrite.lock-timeout=" + KeystoreRewrite.DEFAULT_LOCK_TIMEOUT)
        .run(context ->
            assertThat(NestedExceptionUtils.getMostSpecificCause(context.getStartupFailure()))
                .hasMessageContaining("needs a WormPort outside the local mode"));
  }

  @ParameterizedTest
  @CsvSource({
    "okei.keystore.rewrite.cron,-",
    "okei.keystore.rewrite.cron,0 0 0 1 * *",
    "okei.keystore.rewrite.cron,0 0 */2 * * *",
    "okei.keystore.rewrite.cron,0 0 * * 1 *",
    "okei.privacy.destruction-verifier.cron,-",
    "okei.privacy.destruction-verifier.cron,0 30 3 * 1 *",
    "okei.privacy.destruction-verifier.cron,0 0 0 1 * *"
  })
  void aCronThatStopsTheControlIsRefusedOutsideTheLocalMode(String property, String expression) {
    worker("production", "worker")
        .withPropertyValues(property + "=" + expression)
        .run(context ->
            assertThat(NestedExceptionUtils.getMostSpecificCause(context.getStartupFailure()))
                .isExactlyInstanceOf(IllegalStateException.class)
                .hasMessageStartingWith("Refusing to start: " + property + " must be ")
                .hasMessageNotContaining("WormPort"));
    worker("test", "worker", "test")
        .withPropertyValues(property + "=" + expression)
        .run(context -> assertThat(context).hasNotFailed());
  }

  @ParameterizedTest
  @CsvSource({
    "okei.keystore.rewrite.cron,0 */15 * * * *",
    "okei.keystore.rewrite.cron,0 0 * * * *",
    "okei.privacy.destruction-verifier.cron,0 30 3 * * *",
    "okei.privacy.destruction-verifier.cron,0 0 */2 * * *"
  })
  void aCronWithinTheLimitPassesTheCheck(String property, String expression) {
    worker("production", "worker")
        .withPropertyValues(property + "=" + expression)
        .run(context ->
            assertThat(NestedExceptionUtils.getMostSpecificCause(context.getStartupFailure()))
                .hasMessageContaining("needs a WormPort outside the local mode"));
  }
}
