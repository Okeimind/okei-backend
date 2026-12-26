package io.github.okeimind.ops.jobs;

import static org.assertj.core.api.Assertions.assertThat;

import com.zaxxer.hikari.HikariDataSource;
import io.github.okeimind.db.MigratedPostgres;
import io.github.okeimind.ops.EphemeralValue;
import io.github.okeimind.ops.Job;
import io.github.okeimind.ops.JobHandler;
import io.github.okeimind.ops.PhasedJobHandler;
import io.github.okeimind.ops.TypedJobHandler;
import io.github.okeimind.ops.internal.jobs.JobLoops;
import io.github.okeimind.ops.internal.jobs.JobPolling;
import io.github.okeimind.ops.jobs.PhasedJobs.JobRow;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * A parada do laço com jobs na fila do PostgreSQL. O prazo é o do construtor do {@link JobPolling},
 * e o relógio que o mede é do teste: o tratador o adianta para gastar o prazo sem espera.
 */
@Testcontainers
class JobRunnerStopIT {

  private static final String SINGLE = "tests.single";
  private static final String NEXT = "tests.that_comes_next";
  private static final Duration STOP_DEADLINE = Duration.ofSeconds(60);

  @Container private static final PostgreSQLContainer POSTGRES = MigratedPostgres.newContainer();

  private static PhasedJobs jobs;
  private static HikariDataSource pool;

  private final AtomicLong elapsed = new AtomicLong();
  private final Queue<UUID> handled = new ConcurrentLinkedQueue<>();
  private final CountDownLatch working = new CountDownLatch(1);
  private final CountDownLatch release = new CountDownLatch(1);

  @BeforeAll
  static void start() throws SQLException {
    jobs = new PhasedJobs(POSTGRES);
    pool = jobs.workerPool(2);
  }

  @AfterAll
  static void close() {
    if (jobs != null) {
      jobs.close();
    }
  }

  /** O lote inteiro cabe: cada job termina e grava uma vez. */
  @Test
  void theClaimedBatchThatFitsInTheDeadlineFinishes() throws Exception {
    List<UUID> batch = enqueue(SINGLE, 3);

    stopDuringTheFirstJob(List.of(single(SINGLE, () -> {})));

    assertThat(handled).containsExactlyInAnyOrderElementsOf(batch);
    for (UUID job : batch) {
      JobRow row = jobs.job(job);
      assertThat(row.status()).isEqualTo("done");
      assertThat(row.attempts()).isEqualTo(1);
    }
  }

  /** O segundo job gasta o prazo: ele termina, e o terceiro não começa e volta logo à fila. */
  @Test
  void theJobThatDoesNotFitDoesNotStartAndGoesBackToTheQueueWithItsAttempt() throws Exception {
    List<UUID> batch = enqueue(SINGLE, 3);

    stopDuringTheFirstJob(
        List.of(
            single(
                SINGLE,
                () -> {
                  if (handled.size() == 2) {
                    elapsed.addAndGet(STOP_DEADLINE.toNanos());
                  }
                })));

    assertThat(handled).hasSize(2);
    List<UUID> left = new ArrayList<>(batch);
    left.removeAll(handled);
    for (UUID job : handled) {
      assertThat(jobs.job(job).status()).isEqualTo("done");
    }
    UUID notStarted = left.getFirst();
    assertUntouched(notStarted);

    var other = PhasedJobs.runner(pool, single(SINGLE, () -> {}));
    assertThat(other.runOnce()).as("sem esperar o lease").isEqualTo(1);
    assertThat(jobs.job(notStarted).status()).isEqualTo("done");
    assertThat(jobs.job(notStarted).attempts()).as("a tentativa não foi gasta").isEqualTo(1);
  }

  /** Em três fases só o job em curso está reivindicado: os outros ficam para outra instância. */
  @Test
  void theCurrentThreePhaseJobFinishesAndTheOthersStayPending() throws Exception {
    List<UUID> all = enqueue(NEXT, 3);

    stopDuringTheFirstJob(List.of(phased(NEXT)));

    assertThat(handled).hasSize(1);
    assertThat(jobs.job(handled.element()).status()).isEqualTo("done");
    List<UUID> left = new ArrayList<>(all);
    left.removeAll(handled);
    for (UUID job : left) {
      assertUntouched(job);
    }
    assertThat(PhasedJobs.runner(pool, phased(NEXT)).runOnce()).isEqualTo(2);
    for (UUID job : left) {
      assertThat(jobs.job(job).status()).isEqualTo("done");
      assertThat(jobs.job(job).attempts()).isEqualTo(1);
    }
  }

  /** A reserva não encurta o job de três fases: ele a atravessa, termina e grava. */
  @Test
  void theThreePhaseJobInProgressCrossesTheReserve() throws Exception {
    UUID job = enqueue(NEXT, 1).getFirst();
    Duration reserve = Duration.ofSeconds(60);
    JobPolling polling =
        JobLoops.polling(
            PhasedJobs.runner(pool, List.of(phased(NEXT))),
            Duration.ofMillis(20),
            reserve.plusMillis(200),
            reserve,
            System::nanoTime);
    CountDownLatch stopped = new CountDownLatch(1);
    polling.start();
    try {
      assertThat(working.await(30, TimeUnit.SECONDS)).isTrue();
      polling.stop(stopped::countDown);
      assertThat(stopped.await(1, TimeUnit.SECONDS)).as("já dentro da reserva").isFalse();
    } finally {
      release.countDown();
      polling.stop();
    }
    assertThat(stopped.await(30, TimeUnit.SECONDS)).isTrue();

    assertThat(handled).containsExactly(job);
    assertThat(jobs.job(job).status()).isEqualTo("done");
    assertThat(jobs.job(job).attempts()).isEqualTo(1);
  }

  /** O tipo seguinte, em cada modo, não é reivindicado depois do pedido de parada. */
  @ParameterizedTest(name = "tipo seguinte em três fases: {0}")
  @ValueSource(booleans = {false, true})
  void nothingIsClaimedAfterTheStop(boolean threePhases) throws Exception {
    UUID current = enqueue(SINGLE, 1).getFirst();
    UUID next = enqueue(NEXT, 1).getFirst();
    TypedJobHandler nextHandler = threePhases ? phased(NEXT) : single(NEXT, () -> {});

    stopDuringTheFirstJob(List.of(single(SINGLE, () -> {}), nextHandler));

    assertThat(handled).containsExactly(current);
    assertUntouched(next);
    assertThat(PhasedJobs.runner(pool, nextHandler).runOnce()).isEqualTo(1);
  }

  /** Com o lote cheio, o laço emendaria outro lote do mesmo tipo. */
  @Test
  void aFullBatchIsNotFollowedByAnotherAfterTheStop() throws Exception {
    List<UUID> all = enqueue(SINGLE, PhasedJobs.BATCH + 1);

    stopDuringTheFirstJob(List.of(single(SINGLE, () -> {})));

    assertThat(handled).hasSize(PhasedJobs.BATCH);
    List<UUID> left = new ArrayList<>(all);
    left.removeAll(handled);
    assertUntouched(left.getFirst());
    assertThat(PhasedJobs.runner(pool, single(SINGLE, () -> {})).runOnce()).isEqualTo(1);
  }

  private void assertUntouched(UUID job) throws SQLException {
    JobRow row = jobs.job(job);
    assertThat(row.status()).isEqualTo("pending");
    assertThat(row.leaseUntil()).isNull();
    assertThat(row.attempts()).isZero();
  }

  private static List<UUID> enqueue(String type, int count) throws SQLException {
    List<UUID> ids = new ArrayList<>();
    for (int i = 0; i < count; i++) {
      ids.add(jobs.enqueue(type).job());
    }
    return ids;
  }

  /** Pede a parada com o primeiro job em curso, só então o solta, e espera o laço acabar. */
  private void stopDuringTheFirstJob(List<TypedJobHandler> handlers) throws Exception {
    JobPolling polling =
        JobLoops.polling(
            PhasedJobs.runner(pool, handlers), Duration.ofMillis(20), STOP_DEADLINE, elapsed::get);
    CountDownLatch stopped = new CountDownLatch(1);
    polling.start();
    try {
      assertThat(working.await(30, TimeUnit.SECONDS)).isTrue();
      polling.stop(stopped::countDown);
      assertThat(polling.isRunning()).isFalse();
      assertThat(stopped.getCount()).as("a parada espera o job em curso").isEqualTo(1);
    } finally {
      release.countDown();
      polling.stop();
    }
    assertThat(stopped.await(30, TimeUnit.SECONDS)).isTrue();
  }

  private void begin(Job job) throws InterruptedException {
    handled.add(job.id());
    working.countDown();
    assertThat(release.await(30, TimeUnit.SECONDS)).isTrue();
  }

  private JobHandler single(String type, Runnable work) {
    return new JobHandler() {
      @Override
      public String type() {
        return type;
      }

      @Override
      public void handle(Job job) throws Exception {
        begin(job);
        work.run();
      }
    };
  }

  private PhasedJobHandler<String, String> phased(String type) {
    return new PhasedJobHandler<>() {
      @Override
      public String type() {
        return type;
      }

      @Override
      public Duration applyDeadline() {
        return Duration.ofSeconds(5);
      }

      @Override
      public Duration callDeadline() {
        return Duration.ofSeconds(30);
      }

      @Override
      public EphemeralValue<String> prepare(Job job) {
        return EphemeralValue.of("value");
      }

      @Override
      public String call(Job job, EphemeralValue<String> value) throws Exception {
        begin(job);
        return "result";
      }

      @Override
      public void apply(Job job, EphemeralValue<String> value, String result) {}
    };
  }
}
