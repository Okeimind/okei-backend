package io.github.okeimind.ops.jobs;

import static org.assertj.core.api.Assertions.assertThat;

import com.zaxxer.hikari.HikariDataSource;
import io.github.okeimind.db.MigratedPostgres;
import io.github.okeimind.ops.Job;
import io.github.okeimind.ops.JobHandler;
import io.github.okeimind.ops.internal.jobs.JobLoops;
import io.github.okeimind.ops.internal.jobs.JobPolling;
import io.github.okeimind.ops.internal.jobs.RunnerLogs;
import io.github.okeimind.ops.jobs.PhasedJobs.Enqueued;
import io.github.okeimind.ops.jobs.PhasedJobs.JobRow;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.context.support.AbstractApplicationContext;
import org.springframework.context.support.DefaultLifecycleProcessor;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** A parada devolve à fila o que não começou, depois que o que cabe no prazo termina. */
@Testcontainers
class JobReleaseStopIT {

  private static final Duration STOP_DEADLINE = Duration.ofSeconds(60);
  private static final AtomicInteger SEQUENCE = new AtomicInteger();

  @Container private static final PostgreSQLContainer POSTGRES = MigratedPostgres.newContainer();

  private static PhasedJobs jobs;
  private static HikariDataSource pool;

  private final String type = "tests.stop-" + SEQUENCE.incrementAndGet();
  private final AtomicLong elapsed = new AtomicLong();
  private final List<UUID> handled = new CopyOnWriteArrayList<>();
  private final CountDownLatch working = new CountDownLatch(1);
  private final CountDownLatch proceed = new CountDownLatch(1);
  private final CountingStore store = new CountingStore(pool);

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

  /** Lote de cinco, com dois dentro do prazo: os outros três voltam e rodam logo em outra. */
  @Test
  void whatDoesNotFitGoesBackAndRunsAtOnceInAnotherInstance() throws Exception {
    List<Enqueued> batch = enqueue(5);

    stopDuringTheFirstJob(spendingTheDeadlineOnJob(2));

    assertThat(handled).hasSize(2);
    List<UUID> left = left(batch);
    assertThat(store.releases()).containsExactlyInAnyOrderElementsOf(left);
    for (Enqueued enqueued : batch) {
      boolean fits = handled.contains(enqueued.job());
      assertState(enqueued.job(), fits ? "done" : "pending", fits ? 1 : 0);
      assertThat(jobs.challenge(enqueued.challenge()).recordedBy()).isEqualTo(fits ? 1 : 0);
    }

    List<UUID> attempts = new ArrayList<>();
    JobHandler other =
        handler(job -> {
          assertThat(job.attempt()).isEqualTo(1);
          attempts.add(job.id());
        });
    assertThat(PhasedJobs.runner(pool, other).runOnce()).as("sem esperar o lease").isEqualTo(3);
    assertThat(attempts).containsExactlyInAnyOrderElementsOf(left);
    for (UUID job : left) {
      assertState(job, "done", 1);
    }
  }

  /** O job em execução na chegada da parada termina, grava uma vez e não é devolvido. */
  @Test
  void theRunningJobFinishesAndIsNotReleased() throws Exception {
    Enqueued running = enqueue(1).getFirst();

    stopDuringTheFirstJob(job -> {});

    assertThat(handled).containsExactly(running.job());
    assertThat(store.releases()).isEmpty();
    assertState(running.job(), "done", 1);
    assertThat(jobs.challenge(running.challenge()).recordedBy()).isEqualTo(1);
  }

  /** Um job travado por outra sessão: a devolução dele falha, e as outras seguem. */
  @Test
  void aReleaseThatFailsDoesNotStopTheOthers() throws Exception {
    List<Enqueued> batch = enqueue(4);
    try (Connection blocking = jobs.admin();
        Statement statement = blocking.createStatement()) {
      blocking.setAutoCommit(false);
      List<String> lines = new ArrayList<>();
      UUID[] stuck = new UUID[1];

      try (RunnerLogs captured = RunnerLogs.start()) {
        stopDuringTheFirstJob(job -> {
          stuck[0] =
              batch.stream()
                  .map(Enqueued::job)
                  .filter(id -> !id.equals(job.id()))
                  .findFirst()
                  .orElseThrow();
          statement.execute("SELECT 1 FROM public.job WHERE id = '" + stuck[0] + "' FOR UPDATE");
          elapsed.addAndGet(STOP_DEADLINE.toNanos());
        });
        lines.addAll(captured.lines());
      }

      List<UUID> left = left(batch);
      assertThat(store.releases()).containsExactlyInAnyOrderElementsOf(left);
      for (UUID job : left) {
        boolean failed = job.equals(stuck[0]);
        JobRow row = jobs.job(job);
        assertThat(row.status()).isEqualTo(failed ? "running" : "pending");
        assertThat(row.attempts()).isEqualTo(failed ? 1 : 0);
        assertThat(lines)
            .filteredOn(line -> line.contains(job.toString()))
            .singleElement()
            .asString()
            .contains(type, failed ? "failed" : "released")
            .doesNotContain("canceling statement");
      }
      blocking.rollback();

      // Como numa queda: volta no vencimento do lease, com a tentativa gasta.
      jobs.rewind(stuck[0], PhasedJobs.LEASE.plusSeconds(1));
      assertThat(PhasedJobs.runner(pool, handler(job -> {})).runOnce()).isEqualTo(3);
      assertState(stuck[0], "done", 2);
    }
  }

  /** O job que não cabe no prazo real é interrompido, e os que nem começaram voltam à fila. */
  @Test
  void theJobThatOutlivesTheDeadlineDoesNotHoldTheOthers() throws Exception {
    List<Enqueued> batch = enqueue(3);
    CountDownLatch never = new CountDownLatch(1);
    JobPolling polling =
        JobLoops.polling(
            PhasedJobs.runner(
                store,
                pool,
                List.of(
                    handler(job -> {
                      working.countDown();
                      never.await(30, TimeUnit.SECONDS);
                    }))),
            Duration.ofMillis(20),
            Duration.ofMillis(5_500),
            System::nanoTime);
    polling.start();
    assertThat(working.await(30, TimeUnit.SECONDS)).isTrue();

    polling.stop();

    assertThat(handled).hasSize(1);
    List<UUID> left = left(batch);
    assertThat(store.releases()).containsExactlyInAnyOrderElementsOf(left);
    for (UUID job : left) {
      assertState(job, "pending", 0);
    }
  }

  /** Na reserva, os que não começaram voltam à fila, e o job em curso ainda termina e grava. */
  @Test
  void theJobInProgressFinishesDuringTheReserve() throws Exception {
    List<Enqueued> batch = enqueue(3);
    CountDownLatch stopped = new CountDownLatch(1);
    JobPolling polling = pollingWithALongReserve(store, pool);
    polling.start();
    try {
      assertThat(working.await(30, TimeUnit.SECONDS)).isTrue();
      polling.stop(stopped::countDown);
      await(() -> store.releases().size() == 2);
      assertThat(stopped.getCount()).as("a parada espera o job em curso").isEqualTo(1);
    } finally {
      proceed.countDown();
      polling.stop();
    }
    assertThat(stopped.await(30, TimeUnit.SECONDS)).isTrue();

    assertThat(handled).hasSize(1);
    List<UUID> left = left(batch);
    assertThat(store.releases()).containsExactlyInAnyOrderElementsOf(left);
    for (Enqueued enqueued : batch) {
      boolean ran = handled.contains(enqueued.job());
      assertState(enqueued.job(), ran ? "done" : "pending", ran ? 1 : 0);
      assertThat(jobs.challenge(enqueued.challenge()).recordedBy()).isEqualTo(ran ? 1 : 0);
    }
  }

  /** O job em curso tem a única conexão: a devolução desiste logo, e o lease fica com o resto. */
  @Test
  void withoutAFreeConnectionTheJobsWaitForTheLease() throws Exception {
    List<Enqueued> batch = enqueue(3);
    CountDownLatch stopped = new CountDownLatch(1);
    try (HikariDataSource single = jobs.workerPool(1);
        RunnerLogs captured = RunnerLogs.start()) {
      CountingStore singleStore = new CountingStore(single);
      JobPolling polling = pollingWithALongReserve(singleStore, single);
      polling.start();
      try {
        assertThat(working.await(30, TimeUnit.SECONDS)).isTrue();
        polling.stop(stopped::countDown);
        await(() -> captured.lines().stream().filter(line -> line.contains("failed")).count() == 2);
      } finally {
        proceed.countDown();
        polling.stop();
      }
      assertThat(stopped.await(30, TimeUnit.SECONDS)).isTrue();
      assertThat(singleStore.releases()).isEmpty();
    }

    assertThat(handled).hasSize(1);
    assertState(handled.getFirst(), "done", 1);
    for (UUID job : left(batch)) {
      assertThat(jobs.job(job).status()).isEqualTo("running");
      assertThat(jobs.job(job).attempts()).isEqualTo(1);
    }
  }

  /** Reserva mais longa que o teste: o que ele espera acontece no começo dela, ou não acontece. */
  private JobPolling pollingWithALongReserve(CountingStore releasing, HikariDataSource worker) {
    JobHandler waiting =
        new JobHandler() {
          @Override
          public String type() {
            return type;
          }

          @Override
          public void handle(Job job) throws Exception {
            handled.add(job.id());
            new JdbcTemplate(worker)
                .update(
                    "UPDATE phases_test.challenge"
                        + " SET recorded_by = coalesce(recorded_by, 0) + 1 WHERE id = ?",
                    job.payload().uuid("challengeId"));
            working.countDown();
            assertThat(proceed.await(60, TimeUnit.SECONDS)).isTrue();
          }
        };
    Duration reserve = Duration.ofSeconds(60);
    return JobLoops.polling(
        PhasedJobs.runner(releasing, worker, List.of(waiting)),
        Duration.ofMillis(20),
        reserve.plusMillis(300),
        reserve,
        System::nanoTime);
  }

  private static void await(BooleanSupplier condition) throws InterruptedException {
    long giveUp = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
    while (!condition.getAsBoolean() && System.nanoTime() < giveUp) {
      Thread.sleep(10);
    }
    assertThat(condition.getAsBoolean()).isTrue();
  }

  /**
   * O contexto do Spring fechando de verdade: depois da fase, o pool fecha. A linha travada segura
   * a devolução, e o pool continua aberto até ela acabar. Sem a reserva, a devolução só viria no
   * fim da fase, bem depois do que o teste espera.
   */
  @Test
  void theReleaseEndsBeforeTheContextClosesThePool() throws Exception {
    List<Enqueued> batch = enqueue(3);
    HikariDataSource own = jobs.workerPool(2);
    CountingStore ownStore = new CountingStore(own);
    JobHandler crossingTheReserve =
        new JobHandler() {
          @Override
          public String type() {
            return type;
          }

          @Override
          public void handle(Job job) throws Exception {
            handled.add(job.id());
            working.countDown();
            assertThat(proceed.await(60, TimeUnit.SECONDS)).isTrue();
          }
        };
    Duration reserve = Duration.ofSeconds(60);
    Duration phase = reserve.plusMillis(300);
    JobPolling polling =
        JobLoops.polling(
            PhasedJobs.runner(ownStore, own, List.of(crossingTheReserve)),
            Duration.ofMillis(20),
            phase,
            reserve,
            System::nanoTime);
    DefaultLifecycleProcessor lifecycle = new DefaultLifecycleProcessor();
    lifecycle.setTimeoutPerShutdownPhase(phase.toMillis());
    try (Connection blocking = jobs.admin();
        Statement statement = blocking.createStatement();
        GenericApplicationContext context = new GenericApplicationContext();
        ExecutorService closing = Executors.newSingleThreadExecutor()) {
      context.registerBean(
          AbstractApplicationContext.LIFECYCLE_PROCESSOR_BEAN_NAME,
          DefaultLifecycleProcessor.class,
          () -> lifecycle);
      context.registerBean("pool", HikariDataSource.class, () -> own);
      context.registerBean("polling", JobPolling.class, () -> polling);
      context.refresh();
      assertThat(working.await(30, TimeUnit.SECONDS)).isTrue();
      List<UUID> left = left(batch);
      blocking.setAutoCommit(false);
      statement.execute(
          "SELECT 1 FROM public.job WHERE id IN ('"
              + left.get(0)
              + "', '"
              + left.get(1)
              + "') FOR UPDATE");

      Future<?> closed = closing.submit(context::close);
      try {
        jobs.awaitWorkerLockWait();
        assertThat(own.isClosed()).as("a devolução ainda precisa do pool").isFalse();
        blocking.rollback();
        await(() -> ownStore.releases().size() == 2);
      } finally {
        blocking.rollback();
        proceed.countDown();
      }
      closed.get(30, TimeUnit.SECONDS);

      assertThat(own.isClosed()).isTrue();
      assertThat(ownStore.releases()).containsExactlyInAnyOrderElementsOf(left);
      for (UUID job : left) {
        assertState(job, "pending", 0);
      }
    }
  }

  @FunctionalInterface
  private interface Work {
    void on(Job job) throws Exception;
  }

  private Work spendingTheDeadlineOnJob(int position) {
    return job -> {
      if (handled.size() == position) {
        elapsed.addAndGet(STOP_DEADLINE.toNanos());
      }
    };
  }

  private List<Enqueued> enqueue(int count) throws SQLException {
    List<Enqueued> batch = new ArrayList<>();
    for (int i = 0; i < count; i++) {
      batch.add(jobs.enqueue(type));
    }
    return batch;
  }

  private List<UUID> left(List<Enqueued> batch) {
    return batch.stream().map(Enqueued::job).filter(job -> !handled.contains(job)).toList();
  }

  private static void assertState(UUID job, String status, int attempts) throws SQLException {
    JobRow row = jobs.job(job);
    assertThat(row.status()).isEqualTo(status);
    assertThat(row.attempts()).isEqualTo(attempts);
    assertThat(row.leaseUntil()).isNull();
  }

  /** Pede a parada com o primeiro job em curso, só então o solta, e espera a parada acabar. */
  private void stopDuringTheFirstJob(Work work) throws Exception {
    JobHandler waiting =
        handler(job -> {
          working.countDown();
          assertThat(proceed.await(30, TimeUnit.SECONDS)).isTrue();
          work.on(job);
        });
    JobPolling polling =
        JobLoops.polling(
            PhasedJobs.runner(store, pool, List.of(waiting)),
            Duration.ofMillis(20),
            STOP_DEADLINE,
            elapsed::get);
    CountDownLatch stopped = new CountDownLatch(1);
    polling.start();
    try {
      assertThat(working.await(30, TimeUnit.SECONDS)).isTrue();
      polling.stop(stopped::countDown);
      JobLoops.awaitStopWaitingForTheLoop();
      assertThat(store.releases()).as("antes de os que cabem terminarem").isEmpty();
    } finally {
      proceed.countDown();
    }
    assertThat(stopped.await(30, TimeUnit.SECONDS)).isTrue();
  }

  /** Soma uma gravação no desafio do job, na transação dele, e faz o trabalho do teste. */
  private JobHandler handler(Work work) {
    return new JobHandler() {
      @Override
      public String type() {
        return type;
      }

      @Override
      public void handle(Job job) throws Exception {
        handled.add(job.id());
        assertThat(
                new JdbcTemplate(pool)
                    .update(
                        "UPDATE phases_test.challenge"
                            + " SET recorded_by = coalesce(recorded_by, 0) + 1 WHERE id = ?",
                        job.payload().uuid("challengeId")))
            .isEqualTo(1);
        work.on(job);
      }
    };
  }
}
