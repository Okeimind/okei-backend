package io.github.okeimind.audit.anchor;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.OkeiApplication;
import io.github.okeimind.privacy.KeystoreTestSupport;
import io.github.okeimind.privacy.internal.keys.KeyMaintenanceSchedules;
import io.github.okeimind.shared.TestEnvironments;
import io.github.okeimind.shared.WormPort;
import io.github.okeimind.shared.adapters.worm.VersionAppendingWorm;
import io.github.okeimind.shared.outbound.TestOutbound;
import io.micrometer.core.instrument.MeterRegistry;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.support.GenericApplicationContext;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Os limites dos agendamentos de segurança na aplicação inteira, no perfil {@code worker}, fora do
 * modo local, com o banco, a WORM (o duplo em compliance), a TSA e o keystore configurados e os
 * valores passados pela linha de comando. Um valor além do limite recusa a subida com o nome da
 * propriedade, também com a configuração automática da âncora ou do keystore excluída; os limites
 * exatos sobem.
 */
@Testcontainers
class SecurityScheduleLimitsIT {

  @Container
  private static final PostgreSQLContainer POSTGRES =
      io.github.okeimind.db.MigratedPostgres.newContainer();

  private static final String ANCHOR = "io.github.okeimind.audit.anchor.AnchorAutoConfiguration";
  private static final String KEYSTORE =
      "io.github.okeimind.privacy.internal.keys.KeyMaintenanceAutoConfiguration";

  private static AnchorRig rig;

  @BeforeAll
  static void start() throws SQLException {
    rig = AnchorRig.start(POSTGRES);
  }

  @AfterAll
  static void stop() {
    if (rig != null) {
      rig.close();
    }
  }

  private static ConfigurableApplicationContext run(String excluded, String... properties)
      throws SQLException {
    AnchorTestPki pki = AnchorTestPki.get();
    List<String> arguments =
        new ArrayList<>(
            List.of(
                "--spring.autoconfigure.exclude=" + excluded,
                "--spring.datasource.url=" + POSTGRES.getJdbcUrl(),
                "--spring.datasource.username=app_worker",
                "--okei.database.migration-role=" + POSTGRES.getUsername(),
                "--spring.datasource.password=" + rig.db.database.passwordOf("app_worker"),
                "--spring.flyway.enabled=false",
                "--okei.jobs.poll-interval=1h",
                "--okei.keystore.maintenance.username=ks_maintainer",
                "--okei.keystore.maintenance.password=unused"));
    for (String property : properties) {
      arguments.add("--" + property);
    }
    return new SpringApplicationBuilder(OkeiApplication.class)
        .properties(TestEnvironments.OUTSIDE_LOCAL_MODE)
        .profiles("worker")
        .web(WebApplicationType.NONE)
        .properties(io.github.okeimind.api.paging.TestCursorKeys.property())
        .properties(KeystoreTestSupport.UNUSED_KEYSTORE)
        .initializers(KeystoreTestSupport.inMemoryKms())
        .initializers(TestOutbound.fixedLookup())
        .initializers(context ->
            ((GenericApplicationContext) context)
                .registerBean(WormPort.class, VersionAppendingWorm::new))
        .properties(
            "okei.worm.minimum-retention=P3650D",
            "okei.tsa.production.url=https://" + TestOutbound.PUBLIC_HOST + "/tsa",
            "okei.tsa.production.trust-anchors=" + pki.anchorOf(pki.production),
            "spring.task.scheduling.pool.size=1")
        .run(arguments.toArray(String[]::new));
  }

  private static void assertRefused(String excluded, String property, String value)
      throws SQLException {
    Throwable failure = null;
    try {
      run(excluded, property + "=" + value).close();
    } catch (RuntimeException e) {
      failure = e;
    }
    assertThat(failure).as(property + "=" + value + " must not start").isNotNull();
    Throwable root = failure;
    while (root.getCause() != null) {
      root = root.getCause();
    }
    assertThat(root)
        .isExactlyInstanceOf(IllegalStateException.class)
        .hasMessageStartingWith("Refusing to start: " + property + " must be ")
        .hasMessageNotContaining(value.length() > 1 ? value : "'" + value + "'");
  }

  static Stream<Arguments> beyondTheLimits() {
    return Stream.of(
        Arguments.of("okei.audit.anchor.interval", "9999ms"),
        Arguments.of("okei.audit.anchor.interval", "60001ms"),
        Arguments.of("okei.audit.anchor.interval", "P3650D"),
        Arguments.of("okei.audit.anchor.lock-at-most-for", "900001ms"),
        Arguments.of("okei.audit.anchor.conference-interval", "3599999ms"),
        Arguments.of("okei.audit.anchor.conference-interval", "86400001ms"),
        Arguments.of("okei.audit.anchor.conference-interval", "P3650D"),
        Arguments.of("okei.audit.anchor.conference-lock-at-most-for", "7200001ms"),
        Arguments.of("okei.audit.verify.gap-limit", "4500001ms"),
        Arguments.of("okei.audit.verify.max-stamp-delay", "300001ms"),
        Arguments.of("okei.keystore.rewrite.retry-interval", "59999ms"),
        Arguments.of("okei.keystore.rewrite.retry-interval", "3600001ms"),
        Arguments.of("okei.keystore.rewrite.lock-timeout", "999us"),
        Arguments.of("okei.keystore.rewrite.lock-timeout", "5001ms"),
        Arguments.of("okei.main-trigger-guard.interval", "3599999ms"),
        Arguments.of("okei.main-trigger-guard.interval", "86400001ms"),
        Arguments.of("okei.security.control.startup-retry-interval", "59999ms"),
        Arguments.of("okei.security.control.startup-retry-interval", "3600001ms"),
        Arguments.of("okei.keystore.rewrite.cron", "-"),
        Arguments.of("okei.keystore.rewrite.cron", "0 0 0 1 * *"),
        Arguments.of("okei.privacy.destruction-verifier.cron", "-"),
        Arguments.of("okei.privacy.destruction-verifier.cron", "0 0 0 1 * *"),
        Arguments.of("okei.privacy.destruction-verifier.cron", "0 30 3 * 1 *"));
  }

  @ParameterizedTest(name = "{0}={1}")
  @MethodSource("beyondTheLimits")
  void aValueBeyondTheLimitRefusesTheStartEvenWithTheAutoConfigurationExcluded(
      String property, String value) throws SQLException {
    assertRefused("", property, value);
    assertRefused(ANCHOR, property, value);
    assertRefused(KEYSTORE, property, value);
    assertRefused(ANCHOR + "," + KEYSTORE, property, value);
  }

  /** Zero e texto ilegível também saem com o nome da propriedade, e não com o erro da ligação. */
  @ParameterizedTest(name = "{0}={1}")
  @MethodSource("unreadable")
  void aZeroOrUnreadableValueIsRefusedByTheSameCheck(String property, String value)
      throws SQLException {
    assertRefused("", property, value);
  }

  static Stream<Arguments> unreadable() {
    return Stream.of(
        Arguments.of("okei.audit.anchor.interval", "0"),
        Arguments.of("okei.audit.anchor.conference-interval", "sometimes"),
        Arguments.of("okei.audit.verify.gap-limit", "0"),
        Arguments.of("okei.audit.verify.max-stamp-delay", "sometimes"),
        Arguments.of("okei.keystore.rewrite.retry-interval", "sometimes"),
        Arguments.of("okei.keystore.rewrite.lock-timeout", "0"),
        Arguments.of("okei.keystore.rewrite.cron", "sometimes"),
        Arguments.of("okei.privacy.destruction-verifier.cron", "0 0 0 30 2 *"));
  }

  private static void assertRuns(ConfigurableApplicationContext context) {
    assertThat(context.isRunning()).isTrue();
    assertThat(context.getBeansOfType(AnchorJob.class)).hasSize(1);
    assertThat(context.getBeansOfType(AnchorConferenceJob.class)).hasSize(1);
    assertThat(context.getBeansOfType(KeyMaintenanceSchedules.class)).hasSize(1);
  }

  /**
   * Controle: sem exclusão, os padrões sobem, e o processo publica o instante da própria subida.
   */
  @Test
  void theDefaultsStartAndTheProcessStartTimeIsPublished() throws SQLException {
    try (ConfigurableApplicationContext context = run("")) {
      assertRuns(context);
      assertThat(
              context
                  .getBean(MeterRegistry.class)
                  .get("process.start.time")
                  .timeGauge()
                  .value(java.util.concurrent.TimeUnit.SECONDS))
          .isPositive();
    }
  }

  @Test
  void everyExactCeilingStarts() throws SQLException {
    try (ConfigurableApplicationContext context =
        run(
            "",
            "okei.audit.anchor.interval=1m",
            "okei.audit.anchor.lock-at-most-for=15m",
            "okei.audit.anchor.conference-interval=1d",
            "okei.audit.anchor.conference-lock-at-most-for=2h",
            "okei.audit.verify.gap-limit=75m",
            "okei.audit.verify.max-stamp-delay=5m",
            "okei.keystore.rewrite.retry-interval=1h",
            "okei.keystore.rewrite.lock-timeout=5s",
            "okei.main-trigger-guard.interval=1d",
            "okei.keystore.rewrite.cron=0 0 * * * *",
            "okei.privacy.destruction-verifier.cron=0 0 0 * * *")) {
      assertRuns(context);
    }
  }

  @Test
  void everyExactFloorStarts() throws SQLException {
    try (ConfigurableApplicationContext context =
        run(
            "",
            "okei.audit.anchor.interval=10s",
            "okei.audit.anchor.conference-interval=1h",
            "okei.keystore.rewrite.retry-interval=1m",
            "okei.keystore.rewrite.lock-timeout=1ms",
            "okei.main-trigger-guard.interval=1h")) {
      assertRuns(context);
    }
  }
}
