package io.github.okeimind.audit.anchor;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.OkeiApplication;
import io.github.okeimind.api.paging.TestCursorKeys;
import io.github.okeimind.db.MigratedPostgres;
import io.github.okeimind.ops.internal.guard.MainTriggerGuardJob;
import io.github.okeimind.privacy.KeystoreTestSupport;
import io.github.okeimind.shared.TestEnvironments;
import io.github.okeimind.shared.WormPort;
import io.github.okeimind.shared.adapters.worm.VersionAppendingWorm;
import io.github.okeimind.shared.outbound.TestOutbound;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.support.GenericApplicationContext;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * A conferência dos gatilhos do banco principal na aplicação inteira, no perfil {@code worker}:
 * fora do modo local ela roda na subida, e sem ela o {@code worker} não sobe. O resto que a subida
 * exige está configurado, para a recusa ser a dela. As exclusões do que ela precisa ficam no {@code
 * WormComplianceIT}, e a ausência nos outros papéis, no {@code ProfilesHealthTest}.
 */
@Testcontainers
class MainTriggerGuardRequiredIT {

  @Container private static final PostgreSQLContainer POSTGRES = MigratedPostgres.newContainer();

  private static final String FINDINGS = "okei.main.trigger.guard.findings";
  private static final String LAST_SUCCESS = "okei.main.trigger.guard.last.success";

  private static MigratedPostgres database;

  @BeforeAll
  static void migrate() throws SQLException {
    database = MigratedPostgres.migrateAsManagedAdministrator(POSTGRES);
  }

  private static SpringApplicationBuilder worker(String environment, String... profiles) {
    AnchorTestPki pki = AnchorTestPki.get();
    return new SpringApplicationBuilder(OkeiApplication.class)
        .properties(environment)
        .profiles(profiles)
        .web(WebApplicationType.NONE)
        .properties(TestCursorKeys.property())
        .properties(KeystoreTestSupport.UNUSED_KEYSTORE)
        .initializers(KeystoreTestSupport.inMemoryKms())
        .initializers(TestOutbound.fixedLookup())
        .initializers(context ->
            ((GenericApplicationContext) context)
                .registerBean(WormPort.class, VersionAppendingWorm::new))
        .properties(
            "okei.worm.minimum-retention=P3650D",
            "okei.tsa.production.url=https://" + TestOutbound.PUBLIC_HOST + "/tsa",
            "okei.tsa.production.trust-anchors=" + pki.anchorOf(pki.production));
  }

  private static SpringApplicationBuilder outsideTheLocalMode() {
    return worker(TestEnvironments.OUTSIDE_LOCAL_MODE, "worker");
  }

  private static String[] arguments(String excluded, String... others) throws SQLException {
    List<String> arguments =
        new ArrayList<>(
            List.of(
                "--spring.autoconfigure.exclude=" + excluded,
                "--spring.datasource.url=" + POSTGRES.getJdbcUrl(),
                "--spring.datasource.username=app_worker",
                "--okei.database.migration-role=" + database.migrationUser(),
                "--spring.datasource.password=" + database.passwordOf("app_worker"),
                "--spring.flyway.enabled=false",
                "--okei.jobs.poll-interval=1h",
                "--okei.keystore.maintenance.username=ks_maintainer",
                "--okei.keystore.maintenance.password=unused"));
    arguments.addAll(List.of(others));
    return arguments.toArray(String[]::new);
  }

  private static Throwable refusal(SpringApplicationBuilder application, String... arguments) {
    Throwable failure = null;
    try {
      application.run(arguments).close();
    } catch (RuntimeException e) {
      failure = e;
    }
    assertThat(failure).as("the worker must not start").isNotNull();
    Throwable root = failure;
    while (root.getCause() != null) {
      root = root.getCause();
    }
    return root;
  }

  /** Controle: a primeira conferência conclui sem achado, com o papel do {@code worker}. */
  @Test
  void theWorkerStartsAndChecksTheMigratedDatabase() throws Exception {
    try (ConfigurableApplicationContext context = outsideTheLocalMode().run(arguments(""))) {
      assertThat(context.getBeansOfType(MainTriggerGuardJob.class)).hasSize(1);
      MeterRegistry registry = context.getBean(MeterRegistry.class);
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
      while (registry.find(LAST_SUCCESS).gauge() == null) {
        assertThat(System.nanoTime()).as("prazo da espera").isLessThan(deadline);
        Thread.sleep(50);
      }
      assertThat(registry.find(FINDINGS).gauges())
          .isNotEmpty()
          .allMatch(MainTriggerGuardRequiredIT::zero);
    }
  }

  private static boolean zero(Gauge gauge) {
    return gauge.value() == 0;
  }

  /** O nome dela na lista de exclusão não a tira: o Spring nem aceita a classe ali. */
  @Test
  void excludingTheCheckRefusesTheStart() throws SQLException {
    String configuration =
        MainTriggerGuardJob.class.getPackageName() + ".MainTriggerGuardConfiguration";

    assertThat(refusal(outsideTheLocalMode(), arguments(configuration)))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining(configuration)
        .hasMessageContaining("not auto-configuration classes");
  }

  /** O laço de tarefas desligado leva a trava e, com ela, a conferência. */
  @Test
  void turningOffTheScheduledTasksRefusesTheStartAndNamesTheCheck() throws SQLException {
    assertThat(refusal(outsideTheLocalMode(), arguments("", "--okei.jobs.enabled=false")))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageStartingWith("Refusing to start: the worker profile needs ")
        .hasMessageContaining("MainTriggerGuardJob outside the local mode")
        .hasMessageContaining("the check of the main database triggers cannot be turned off")
        .hasMessageNotContaining(POSTGRES.getJdbcUrl());
  }

  @Test
  void inTheLocalModeTheWorkerStartsWithoutTheCheck() throws SQLException {
    try (ConfigurableApplicationContext context =
        worker(TestEnvironments.TEST, "worker", "test")
            .run(arguments("", "--okei.jobs.enabled=false"))) {
      assertThat(context.isRunning()).isTrue();
      assertThat(context.getBeansOfType(MainTriggerGuardJob.class)).isEmpty();
    }
  }
}
