package io.github.okeimind.audit.anchor;

import static io.github.okeimind.audit.anchor.AnchorRig.PRODUCTION;
import static io.github.okeimind.audit.anchor.AnchorRig.SANDBOX;
import static io.github.okeimind.shared.ControlRuns.ALL;
import static org.assertj.core.api.Assertions.assertThat;

import com.zaxxer.hikari.HikariDataSource;
import io.github.okeimind.db.ControlRunFixture;
import io.github.okeimind.db.KeystorePostgres;
import io.github.okeimind.db.MigratedPostgres;
import io.github.okeimind.privacy.internal.keys.KeyMaintenanceSchedules;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * A conferência diária e o verificador de destruição depois da subida do {@code worker}: o gauge
 * sai da conclusão gravada, e a primeira rodada sai pelo tempo que falta. O passado está só no
 * banco, posto pela fixture, e o relógio da aplicação fica dez horas à frente.
 */
@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
class ControlStartupRunIT {

  private static final String ANCHOR_CONFERENCE = "anchor_conference";
  private static final String DESTRUCTION_VERIFIER = "destruction_verifier";
  private static final String CONFERENCE_GAUGE = "okei.anchor.conference.last.success";
  private static final String VERIFIER_GAUGE = "okei.privacy.destruction.verifier.last.success";

  /** Folga entre a leitura do banco e a leitura da espera, com a máquina carregada. */
  private static final Duration SLACK = Duration.ofMinutes(2);

  @Container private static final PostgreSQLContainer MAIN = MigratedPostgres.newContainer();
  @Container private static final PostgreSQLContainer KEYSTORE = KeystorePostgres.newContainer();

  private static MigratedPostgres main;
  private static KeystorePostgres keystore;
  private static ControlRunFixture runs;

  @BeforeAll
  static void migrate() {
    main = MigratedPostgres.migrate(MAIN);
    keystore = KeystorePostgres.migrate(KEYSTORE);
    runs = new ControlRunFixture(main);
  }

  @BeforeEach
  void clear() throws Exception {
    runs.clear();
  }

  private static ControlWorker worker(HoldingWorm worm, String... properties) throws Exception {
    return ControlWorker.start(main, keystore, worm, properties);
  }

  private static void allConcludedAgo(String ago) throws Exception {
    runs.concludedAgo(ANCHOR_CONFERENCE, PRODUCTION, ago);
    runs.concludedAgo(ANCHOR_CONFERENCE, SANDBOX, ago);
    runs.concludedAgo(DESTRUCTION_VERIFIER, ALL, ago);
  }

  private static void awaitFirstRuns(ControlWorker worker) throws Exception {
    worker.awaitFirstRun(ControlWorker.CONFERENCE, PRODUCTION);
    worker.awaitFirstRun(ControlWorker.CONFERENCE, SANDBOX);
    worker.awaitFirstRun(ControlWorker.VERIFIER, ALL);
  }

  private static long conclusions(String control, String environment) throws Exception {
    return runs.row(control, environment).map(ControlRunFixture.Row::conclusions).orElse(0L);
  }

  private static double recorded(String control, String environment) throws Exception {
    return runs.row(control, environment).orElseThrow().concludedAt().getEpochSecond();
  }

  private static @Nullable Double gauge(ControlWorker worker, String name, String... tags) {
    Gauge gauge = worker.context.getBean(MeterRegistry.class).find(name).tags(tags).gauge();
    return gauge == null ? null : gauge.value();
  }

  private static void assertAbout(Duration remaining, Duration expected) {
    assertThat(remaining).isBetween(expected.minus(SLACK), expected);
  }

  @Test
  void withoutARecordedConclusionBothControlsRunRightAfterTheStart() throws Exception {
    try (ControlWorker worker = worker(HoldingWorm.open())) {
      awaitFirstRuns(worker);

      for (String environment : List.of(PRODUCTION, SANDBOX)) {
        assertThat(conclusions(ANCHOR_CONFERENCE, environment)).as(environment).isEqualTo(1);
        assertThat(gauge(worker, CONFERENCE_GAUGE, "environment", environment))
            .isEqualTo(recorded(ANCHOR_CONFERENCE, environment));
      }
      assertThat(conclusions(DESTRUCTION_VERIFIER, ALL)).isEqualTo(1);
      assertThat(gauge(worker, VERIFIER_GAUGE)).isEqualTo(recorded(DESTRUCTION_VERIFIER, ALL));
    }
  }

  /** Cada ambiente da conferência espera o que falta para ele, e nada roda antes. */
  @Test
  void aRecentConclusionSeedsTheGaugeAndTheFirstRunWaitsForTheRestOfTheInterval() throws Exception {
    runs.concludedAgo(ANCHOR_CONFERENCE, PRODUCTION, "1 hour");
    runs.concludedAgo(ANCHOR_CONFERENCE, SANDBOX, "20 hours");
    runs.concludedAgo(DESTRUCTION_VERIFIER, ALL, "20 hours");

    try (ControlWorker worker = worker(HoldingWorm.open())) {
      assertThat(gauge(worker, CONFERENCE_GAUGE, "environment", PRODUCTION))
          .isEqualTo(recorded(ANCHOR_CONFERENCE, PRODUCTION));
      assertThat(gauge(worker, CONFERENCE_GAUGE, "environment", SANDBOX))
          .isEqualTo(recorded(ANCHOR_CONFERENCE, SANDBOX));
      assertThat(gauge(worker, VERIFIER_GAUGE)).isEqualTo(recorded(DESTRUCTION_VERIFIER, ALL));

      assertAbout(worker.untilFirstRun(ControlWorker.CONFERENCE, PRODUCTION), Duration.ofHours(23));
      assertAbout(worker.untilFirstRun(ControlWorker.CONFERENCE, SANDBOX), Duration.ofHours(4));
      assertAbout(worker.untilFirstRun(ControlWorker.VERIFIER, ALL), Duration.ofHours(4));
      assertThat(conclusions(ANCHOR_CONFERENCE, PRODUCTION)).isEqualTo(1);
      assertThat(conclusions(ANCHOR_CONFERENCE, SANDBOX)).isEqualTo(1);
      assertThat(conclusions(DESTRUCTION_VERIFIER, ALL)).isEqualTo(1);
    }
  }

  @Test
  void anOverdueConclusionRunsRightAfterTheStart() throws Exception {
    allConcludedAgo("26 hours");

    try (ControlWorker worker = worker(HoldingWorm.open())) {
      awaitFirstRuns(worker);

      assertThat(conclusions(ANCHOR_CONFERENCE, PRODUCTION)).isEqualTo(2);
      assertThat(conclusions(ANCHOR_CONFERENCE, SANDBOX)).isEqualTo(2);
      assertThat(conclusions(DESTRUCTION_VERIFIER, ALL)).isEqualTo(2);
      assertThat(runs.row(DESTRUCTION_VERIFIER, ALL).orElseThrow().secondsAgo()).isLessThan(120);
    }
  }

  /** O intervalo é o configurado: o da conferência e o maior entre dois disparos do cron. */
  @Test
  void theIntervalsComeFromTheConfiguredSchedules() throws Exception {
    allConcludedAgo("1 hour");

    try (ControlWorker worker =
        worker(
            HoldingWorm.open(),
            "okei.audit.anchor.conference-interval=5h",
            "okei.privacy.destruction-verifier.cron=0 0 0,3,12 * * *")) {
      assertAbout(worker.untilFirstRun(ControlWorker.CONFERENCE, PRODUCTION), Duration.ofHours(4));
      assertAbout(worker.untilFirstRun(ControlWorker.VERIFIER, ALL), Duration.ofHours(11));
    }
  }

  /**
   * A primeira instância segura a trava dos dois controles, com as rodadas paradas na WORM. A
   * segunda, com a WORM livre, tenta as dela e não conclui nada. Liberada a primeira, cada controle
   * concluiu uma vez só.
   */
  @Test
  void twoInstancesStartingTogetherRunEachControlOnce() throws Exception {
    HoldingWorm held = HoldingWorm.held();
    try (ControlWorker first = worker(held)) {
      ControlWorker.await(() -> locked("audit-anchor-conference", "destruction-verifier"));
      try (ControlWorker second = worker(HoldingWorm.open())) {
        awaitFirstRuns(second);
        assertThat(conclusions(ANCHOR_CONFERENCE, PRODUCTION)).isZero();
        assertThat(conclusions(ANCHOR_CONFERENCE, SANDBOX)).isZero();
        assertThat(conclusions(DESTRUCTION_VERIFIER, ALL)).isZero();

        held.release();
        awaitFirstRuns(first);
        assertThat(conclusions(ANCHOR_CONFERENCE, PRODUCTION)).isEqualTo(1);
        assertThat(conclusions(ANCHOR_CONFERENCE, SANDBOX)).isEqualTo(1);
        assertThat(conclusions(DESTRUCTION_VERIFIER, ALL)).isEqualTo(1);
      }
    } finally {
      held.release();
    }
  }

  private static boolean locked(String... names) throws Exception {
    try (var admin = main.admin();
        var statement =
            admin.prepareStatement(
                "SELECT count(*) FROM public.shedlock"
                    + " WHERE name = ANY (?) AND lock_until > now()")) {
      statement.setArray(1, admin.createArrayOf("text", names));
      try (var result = statement.executeQuery()) {
        result.next();
        return result.getInt(1) == names.length;
      }
    }
  }

  /**
   * A outra instância concluiu enquanto esta esperava a vez: a rodada da subida não repete. Com a
   * mesma conclusão que a motivou ainda na linha, roda.
   */
  @Test
  void aRunAlreadyConcludedByAnotherInstanceIsNotRepeated() throws Exception {
    allConcludedAgo("1 hour");
    Instant conference = runs.row(ANCHOR_CONFERENCE, PRODUCTION).orElseThrow().concludedAt();
    Instant verification = runs.row(DESTRUCTION_VERIFIER, ALL).orElseThrow().concludedAt();

    try (ControlWorker worker = worker(HoldingWorm.open())) {
      AnchorConferenceJob job = worker.context.getBean(AnchorConferenceJob.class);
      KeyMaintenanceSchedules schedules = worker.context.getBean(KeyMaintenanceSchedules.class);
      job.conferAtStartup(PRODUCTION, null);
      job.conferAtStartup(PRODUCTION, conference.minusSeconds(3600));
      schedules.verifyDestructionsAtStartup(null);
      assertThat(conclusions(ANCHOR_CONFERENCE, PRODUCTION)).isEqualTo(1);
      assertThat(conclusions(DESTRUCTION_VERIFIER, ALL)).isEqualTo(1);

      job.conferAtStartup(PRODUCTION, conference);
      schedules.verifyDestructionsAtStartup(verification);
      assertThat(conclusions(ANCHOR_CONFERENCE, PRODUCTION)).isEqualTo(2);
      assertThat(conclusions(ANCHOR_CONFERENCE, SANDBOX)).as("só o ambiente pedido").isEqualTo(1);
      assertThat(conclusions(DESTRUCTION_VERIFIER, ALL)).isEqualTo(2);
    }
  }

  /** Com as duas rodadas paradas na WORM, a subida termina do mesmo jeito. */
  @Test
  void aStuckRunDoesNotHoldTheStart() throws Exception {
    HoldingWorm held = HoldingWorm.held();
    try (ControlWorker worker = worker(held)) {
      assertThat(worker.context.isActive()).isTrue();
      ControlWorker.await(() -> locked("audit-anchor-conference", "destruction-verifier"));
      assertThat(worker.startup(ControlWorker.CONFERENCE).firstRunFinished(PRODUCTION)).isFalse();
      assertThat(worker.startup(ControlWorker.VERIFIER).firstRunFinished(ALL)).isFalse();
      held.release();
      awaitFirstRuns(worker);
      assertThat(conclusions(DESTRUCTION_VERIFIER, ALL)).isEqualTo(1);
    } finally {
      held.release();
    }
  }

  /**
   * Parada normal com as duas rodadas no meio: cada uma é interrompida, solta a trava com o banco
   * ainda aberto e não conclui. A WORM demora um segundo para devolver a chamada interrompida, mais
   * que o fechamento do pool: a trava solta só é possível se o pool espera. A subida seguinte roda
   * os dois controles na hora.
   */
  @Test
  void stoppingInTheMiddleOfARunReleasesTheLocksAndTheNextStartRuns() throws Exception {
    HoldingWorm held = HoldingWorm.held();
    ControlWorker stopping = worker(held);
    HikariDataSource pool = (HikariDataSource) stopping.context.getBean("dataSource");
    try {
      ControlWorker.await(() -> locked("audit-anchor-conference", "destruction-verifier"));
      assertThat(lockTerm("audit-anchor-conference")).isEqualTo(Duration.ofHours(1));
      assertThat(lockTerm("destruction-verifier")).isEqualTo(Duration.ofMinutes(30));
    } finally {
      stopping.close();
    }
    assertThat(pool.isClosed()).as("o pool que solta a trava fechou").isTrue();
    assertThat(locked("audit-anchor-conference")).as("conferência").isFalse();
    assertThat(locked("destruction-verifier")).as("verificador").isFalse();
    assertThat(conclusions(ANCHOR_CONFERENCE, PRODUCTION)).isZero();
    assertThat(conclusions(DESTRUCTION_VERIFIER, ALL)).isZero();

    try (ControlWorker next = worker(HoldingWorm.open())) {
      awaitFirstRuns(next);
      assertThat(conclusions(ANCHOR_CONFERENCE, PRODUCTION)).isEqualTo(1);
      assertThat(conclusions(ANCHOR_CONFERENCE, SANDBOX)).isEqualTo(1);
      assertThat(conclusions(DESTRUCTION_VERIFIER, ALL)).isEqualTo(1);
    }
  }

  /** O prazo que a rodada em andamento gravou na trava, pela hora do banco. */
  private static Duration lockTerm(String name) throws Exception {
    try (var admin = main.admin();
        var statement =
            admin.prepareStatement(
                "SELECT (EXTRACT(EPOCH FROM lock_until - locked_at) * 1000)::bigint"
                    + " FROM public.shedlock WHERE name = ?")) {
      statement.setString(1, name);
      try (var result = statement.executeQuery()) {
        result.next();
        return Duration.ofMillis(result.getLong(1));
      }
    }
  }

  @Test
  void aFailedRunIsLoggedByItsClassAndTheWorkerStaysUp(CapturedOutput output) throws Exception {
    try (ControlWorker worker = worker(HoldingWorm.failing())) {
      awaitFirstRuns(worker);

      assertThat(worker.context.isActive()).isTrue();
      assertThat(conclusions(ANCHOR_CONFERENCE, PRODUCTION)).isZero();
      assertThat(conclusions(ANCHOR_CONFERENCE, SANDBOX)).isZero();
      assertThat(conclusions(DESTRUCTION_VERIFIER, ALL)).isZero();
      assertThat(gauge(worker, CONFERENCE_GAUGE)).isNull();
      assertThat(gauge(worker, VERIFIER_GAUGE)).isNull();
    }
    assertThat(output)
        .containsOnlyOnce(
            "key destruction verifier failed: io.github.okeimind.shared.WormException")
        .contains("anchor conference: environment=production outcome=WORM_UNAVAILABLE")
        .doesNotContain("WORM listing failed");
  }
}
