package io.github.okeimind.audit.anchor;

import static io.github.okeimind.audit.anchor.AnchorRig.PRODUCTION;
import static io.github.okeimind.audit.anchor.AnchorRig.SANDBOX;
import static io.github.okeimind.shared.ControlRuns.ALL;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.db.ControlRunFixture;
import io.github.okeimind.db.KeystorePostgres;
import io.github.okeimind.db.MigratedPostgres;
import io.github.okeimind.privacy.internal.keys.KeyMaintenanceSchedules;
import io.micrometer.core.instrument.MeterRegistry;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.scheduling.config.CronTask;
import org.springframework.scheduling.config.FixedDelayTask;
import org.springframework.scheduling.config.ScheduledTask;
import org.springframework.scheduling.config.ScheduledTaskHolder;
import org.springframework.scheduling.config.Task;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * A rodada da subida que não concluiu se repete até haver uma conclusão nova, no {@code worker}
 * inteiro, com as travas de verdade. O intervalo da repetição é curto; o padrão e os limites dele
 * são conferidos em {@code ControlStartupConfigTest}.
 */
@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
class ControlStartupRepeatIT {

  private static final String CONFERENCE_LOCK = "audit-anchor-conference";
  private static final String VERIFIER_LOCK = "destruction-verifier";
  private static final String RETRY = "okei.security.control.startup-retry-interval=";
  private static final String EVERY_SECOND = RETRY + "1s";

  /** Três repetições: o bastante para uma que não parou aparecer. */
  private static final Duration THREE_REPETITIONS = Duration.ofSeconds(3);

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
    try (Connection admin = main.admin();
        Statement statement = admin.createStatement()) {
      statement.execute("DELETE FROM public.shedlock");
    }
  }

  private static ControlWorker worker(HoldingWorm worm, String... properties) throws Exception {
    return ControlWorker.start(main, keystore, worm, properties);
  }

  /** Outra instância tem as duas travas até a hora do banco mais o intervalo dado. */
  private static void lockedByAnotherInstance(String fromNow) throws SQLException {
    try (Connection admin = main.admin();
        PreparedStatement statement =
            admin.prepareStatement(
                "INSERT INTO public.shedlock (name, lock_until, locked_at, locked_by)"
                    + " VALUES (?, now() + ?::interval, now(), 'another-instance')"
                    + " ON CONFLICT (name) DO UPDATE SET lock_until = EXCLUDED.lock_until")) {
      for (String name : List.of(CONFERENCE_LOCK, VERIFIER_LOCK)) {
        statement.setString(1, name);
        statement.setString(2, fromNow);
        statement.executeUpdate();
      }
    }
  }

  private static double secondsLeft(String lock) throws SQLException {
    try (Connection admin = main.admin();
        PreparedStatement statement =
            admin.prepareStatement(
                "SELECT EXTRACT(EPOCH FROM lock_until - now()) FROM public.shedlock"
                    + " WHERE name = ?")) {
      statement.setString(1, lock);
      try (ResultSet result = statement.executeQuery()) {
        assertThat(result.next()).isTrue();
        return result.getDouble(1);
      }
    }
  }

  private static List<Long> conclusions() throws SQLException {
    return List.of(
        conclusions("anchor_conference", PRODUCTION),
        conclusions("anchor_conference", SANDBOX),
        conclusions("destruction_verifier", ALL));
  }

  private static long conclusions(String control, String environment) throws SQLException {
    return runs.row(control, environment).map(ControlRunFixture.Row::conclusions).orElse(0L);
  }

  /** As três séries têm uma repetição à espera, ou nenhuma tem. */
  private static void awaitRetries(ControlWorker worker, boolean waiting) throws Exception {
    ControlWorker.await(() ->
        waits(worker, ControlWorker.CONFERENCE, PRODUCTION) == waiting
            && waits(worker, ControlWorker.CONFERENCE, SANDBOX) == waiting
            && waits(worker, ControlWorker.VERIFIER, ALL) == waiting);
  }

  private static boolean waits(ControlWorker worker, String bean, String environment) {
    return worker.startup(bean).untilRetry(environment).isPresent();
  }

  private static void awaitOneConclusionEach() throws Exception {
    ControlWorker.await(() -> conclusions().stream().noneMatch(count -> count == 0));
  }

  @Test
  void aLockHeldByAnotherInstanceDelaysTheRunUntilTheNextRepetition() throws Exception {
    lockedByAnotherInstance("20 minutes");
    try (ControlWorker worker = worker(HoldingWorm.open(), EVERY_SECOND)) {
      awaitRetries(worker, true);
      Thread.sleep(THREE_REPETITIONS);
      assertThat(conclusions()).containsOnly(0L);

      lockedByAnotherInstance("0 seconds");

      awaitOneConclusionEach();
      Thread.sleep(THREE_REPETITIONS);
      assertThat(conclusions()).as("a repetição parou na conclusão").containsOnly(1L);
      awaitRetries(worker, false);
    }
  }

  @Test
  void aControlThatFailsIsRepeatedUntilItConcludes(CapturedOutput output) throws Exception {
    HoldingWorm worm = HoldingWorm.failing();
    try (ControlWorker worker = worker(worm, EVERY_SECOND)) {
      ControlWorker.await(() -> failures(output) >= 2);
      assertThat(worker.context.isActive()).isTrue();
      assertThat(conclusions()).containsOnly(0L);

      worm.recover();

      awaitOneConclusionEach();
      Thread.sleep(THREE_REPETITIONS);
      assertThat(conclusions()).containsOnly(1L);
    }
    assertThat(output).doesNotContain("WORM listing failed");
  }

  private static long failures(CapturedOutput output) {
    return output
        .getAll()
        .lines()
        .filter(line ->
            line.contains(
                "key destruction verifier failed: io.github.okeimind.shared.WormException"))
        .count();
  }

  @Test
  void twoInstancesRepeatingTogetherRunEachControlOnce() throws Exception {
    lockedByAnotherInstance("20 minutes");
    try (ControlWorker first = worker(HoldingWorm.open(), EVERY_SECOND);
        ControlWorker second = worker(HoldingWorm.open(), EVERY_SECOND)) {
      awaitRetries(first, true);
      awaitRetries(second, true);

      lockedByAnotherInstance("0 seconds");

      awaitOneConclusionEach();
      Thread.sleep(THREE_REPETITIONS);
      assertThat(conclusions()).containsOnly(1L);
    }
  }

  /** O agendamento normal concluiu antes da repetição: ela para sem rodar de novo. */
  @Test
  void aConclusionOfTheRegularScheduleStopsTheRepetition() throws Exception {
    lockedByAnotherInstance("20 minutes");
    try (ControlWorker worker = worker(HoldingWorm.open(), RETRY + "15s")) {
      awaitRetries(worker, true);
      lockedByAnotherInstance("0 seconds");
      worker.context.getBean(AnchorConferenceJob.class).confer();
      worker.context.getBean(KeyMaintenanceSchedules.class).verifyDestructions();
      assertThat(conclusions()).containsOnly(1L);

      awaitRetries(worker, false);

      Thread.sleep(THREE_REPETITIONS);
      assertThat(conclusions()).containsOnly(1L);
    }
  }

  /** As tarefas agendadas são as mesmas, nos mesmos horários, antes, durante e depois. */
  @Test
  void theRepetitionDoesNotChangeTheRegularSchedule() throws Exception {
    lockedByAnotherInstance("20 minutes");
    try (ControlWorker worker = worker(HoldingWorm.open(), EVERY_SECOND)) {
      Set<ScheduledTask> before = tasks(worker);
      assertThat(before.stream().map(ScheduledTask::getTask).map(ControlStartupRepeatIT::when))
          .containsExactlyInAnyOrder("PT1M", "PT24H", "0 */15 * * * *", "0 30 3 * * *");
      awaitRetries(worker, true);
      assertThat(tasks(worker)).isEqualTo(before);

      lockedByAnotherInstance("0 seconds");
      awaitOneConclusionEach();

      assertThat(tasks(worker)).isEqualTo(before);
    }
  }

  private static Set<ScheduledTask> tasks(ControlWorker worker) {
    return worker.context.getBeansOfType(ScheduledTaskHolder.class).values().stream()
        .flatMap(holder -> holder.getScheduledTasks().stream())
        .collect(Collectors.toSet());
  }

  private static String when(Task task) {
    return switch (task) {
      case CronTask cron -> cron.getExpression();
      case FixedDelayTask delay -> delay.getIntervalDuration().toString();
      default -> task.toString();
    };
  }

  /**
   * As travas ficaram 30 dias no futuro. Na primeira tentativa, o {@code worker} as corta para o
   * teto de cada tarefa e conta a anomalia, e a repetição roda quando elas vencem.
   */
  @Test
  void theWorkerCutsALockFromTheFutureAndTheRepetitionRunsWhenItEnds(CapturedOutput output)
      throws Exception {
    lockedByAnotherInstance("30 days");
    try (ControlWorker worker = worker(HoldingWorm.open(), EVERY_SECOND)) {
      awaitRetries(worker, true);

      for (Map.Entry<String, Double> term :
          Map.of(CONFERENCE_LOCK, 7200.0, VERIFIER_LOCK, 1800.0).entrySet()) {
        assertThat(secondsLeft(term.getKey()))
            .as(term.getKey())
            .isBetween(term.getValue() - 120, term.getValue());
        assertThat(
                worker
                    .context
                    .getBean(MeterRegistry.class)
                    .get("okei.scheduler.lock.clock.anomaly")
                    .tag("task", term.getKey())
                    .counter()
                    .count())
            .as(term.getKey())
            .isEqualTo(1);
      }
      assertThat(conclusions()).as("o corte não solta a trava").containsOnly(0L);
      // Cada corte achou a tarefa e o agendador do worker para a tentativa única
      assertThat(output)
          .contains("scheduler lock retry scheduled: task=" + CONFERENCE_LOCK)
          .contains("scheduler lock retry scheduled: task=" + VERIFIER_LOCK)
          .doesNotContain("scheduler lock retry failed");

      // O prazo passou
      lockedByAnotherInstance("0 seconds");
      awaitOneConclusionEach();
    }
  }
}
