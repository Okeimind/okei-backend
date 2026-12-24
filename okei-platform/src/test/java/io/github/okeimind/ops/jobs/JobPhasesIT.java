package io.github.okeimind.ops.jobs;

import static org.assertj.core.api.Assertions.assertThat;

import com.zaxxer.hikari.HikariDataSource;
import io.github.okeimind.db.MigratedPostgres;
import io.github.okeimind.ops.EphemeralValue;
import io.github.okeimind.ops.Job;
import io.github.okeimind.ops.PermanentJobFailureException;
import io.github.okeimind.ops.internal.jobs.JobRunner;
import io.github.okeimind.ops.jobs.ChallengeHandler.Outcome;
import io.github.okeimind.ops.jobs.ChallengeHandler.Provider;
import io.github.okeimind.ops.jobs.PhasedJobs.Challenge;
import io.github.okeimind.ops.jobs.PhasedJobs.Enqueued;
import io.github.okeimind.ops.jobs.PhasedJobs.JobRow;
import java.io.IOException;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Modo de três fases sobre o PostgreSQL com as migrações reais: a chamada sem transação nem
 * conexão, a tentativa atrasada que não grava, o resultado e a falha da chamada. O worker roda como
 * {@code app_worker} num pool de uma conexão; a tentativa concorrente tem o pool dela.
 */
@Testcontainers
class JobPhasesIT {

  private static final byte[] HMAC_KEY = new byte[32];

  static {
    new java.security.SecureRandom().nextBytes(HMAC_KEY);
  }

  /**
   * Prazo da primeira fase que espera o outro worker. Com o prazo comum, numa máquina lenta, a fase
   * cairia por tempo antes da conferência do lease, e o caso passaria sem provar nada.
   */
  private static final Duration WAITS_FOR_THE_OTHER_WORKER = Duration.ofSeconds(28);

  @Container private static final PostgreSQLContainer POSTGRES = MigratedPostgres.newContainer();

  private static PhasedJobs jobs;
  private static HikariDataSource pool;
  private static HikariDataSource otherPool;

  @BeforeAll
  static void start() throws SQLException {
    jobs = new PhasedJobs(POSTGRES);
    pool = jobs.workerPool(1);
    otherPool = jobs.workerPool(1);
  }

  @AfterAll
  static void stop() {
    if (jobs != null) {
      jobs.close();
    }
  }

  // Chamada sem transação nem conexão

  @Test
  void anotherThreadGetsTheOnlyConnectionWhileTheCallWaits() throws Exception {
    String type = "test.slow-call";
    Enqueued enqueued = jobs.enqueue(type);
    CountDownLatch calling = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    JobRunner runner =
        runner(
            type,
            (job, value) -> {
              calling.countDown();
              assertThat(release.await(60, TimeUnit.SECONDS)).isTrue();
              return Outcome.ACCEPTED;
            });
    ExecutorService executor = Executors.newFixedThreadPool(2);
    try {
      Future<Integer> work = executor.submit(() -> runner.runOnce(type));
      assertThat(calling.await(30, TimeUnit.SECONDS)).isTrue();

      assertThat(jobs.workerTransactions()).as("transações do worker durante a chamada").isZero();
      assertThat(jobs.challenge(enqueued.challenge()).hmac())
          .as("COMMIT da primeira fase")
          .isNotNull();
      Future<Integer> borrowed =
          executor.submit(() -> {
            try (Connection connection = pool.getConnection();
                Statement statement = connection.createStatement();
                ResultSet result = statement.executeQuery("SELECT 1")) {
              result.next();
              return result.getInt(1);
            }
          });
      assertThat(borrowed.get(10, TimeUnit.SECONDS)).isEqualTo(1);
      assertThat(work.isDone()).isFalse();

      release.countDown();
      assertThat(work.get(30, TimeUnit.SECONDS)).isEqualTo(1);
    } finally {
      release.countDown();
      executor.shutdownNow();
    }
    assertThat(jobs.job(enqueued.job()).status()).isEqualTo("done");
  }

  // Lease

  /** A tentativa 1 volta da chamada depois de a tentativa 2 concluir o job. */
  @Test
  void lateAttemptDoesNotOverwriteTheOneThatFinished() throws Exception {
    String type = "test.late-after-done";
    Enqueued enqueued = jobs.enqueue(type);
    JobRunner second = runnerOn(otherPool, type, (job, value) -> Outcome.ACCEPTED);
    JobRunner first =
        runner(
            type,
            (job, value) -> {
              jobs.rewind(job.id(), PhasedJobs.LEASE);
              assertThat(second.runOnce(type)).isEqualTo(1);
              return Outcome.REFUSED;
            });

    assertThat(first.runOnce(type)).isEqualTo(1);

    Challenge challenge = jobs.challenge(enqueued.challenge());
    assertThat(challenge.status()).isEqualTo("accepted");
    assertThat(challenge.recordedBy()).isEqualTo(2);
    JobRow row = jobs.job(enqueued.job());
    assertThat(row.status()).isEqualTo("done");
    assertThat(row.attempts()).isEqualTo(2);
  }

  /** A tentativa 1 volta da chamada com a tentativa 2 ainda na dela: nada muda no job nem fora. */
  @Test
  void lateAttemptRecordsNothingWhileTheNextOneRuns() throws Exception {
    String type = "test.late-while-running";
    Enqueued enqueued = jobs.enqueue(type);
    AtomicInteger recordedDuringTheSecond = new AtomicInteger(-1);
    CountDownLatch secondCalling = new CountDownLatch(1);
    CountDownLatch firstEnded = new CountDownLatch(1);
    JobRunner second =
        runnerOn(
            otherPool,
            type,
            (job, value) -> {
              secondCalling.countDown();
              assertThat(firstEnded.await(60, TimeUnit.SECONDS)).isTrue();
              recordedDuringTheSecond.set(jobs.challenge(enqueued.challenge()).recordedBy());
              JobRow row = jobs.job(job.id());
              assertThat(row.status()).isEqualTo("running");
              assertThat(row.attempts()).isEqualTo(2);
              return Outcome.ACCEPTED;
            });
    ExecutorService executor = Executors.newSingleThreadExecutor();
    try {
      AtomicInteger secondClaimed = new AtomicInteger();
      JobRunner first =
          runner(
              type,
              (job, value) -> {
                jobs.rewind(job.id(), PhasedJobs.LEASE);
                executor.submit(() -> secondClaimed.set(second.runOnce(type)));
                assertThat(secondCalling.await(30, TimeUnit.SECONDS)).isTrue();
                return Outcome.REFUSED;
              });
      assertThat(first.runOnce(type)).isEqualTo(1);
      firstEnded.countDown();
      executor.shutdown();
      assertThat(executor.awaitTermination(30, TimeUnit.SECONDS)).isTrue();
      assertThat(secondClaimed).hasValue(1);
    } finally {
      firstEnded.countDown();
      executor.shutdownNow();
    }

    assertThat(recordedDuringTheSecond).hasValue(0);
    assertThat(jobs.challenge(enqueued.challenge()).recordedBy()).isEqualTo(2);
    assertThat(jobs.job(enqueued.job()).status()).isEqualTo("done");
  }

  /**
   * O lease vence e outro worker pega o job enquanto a primeira fase ainda grava. Sem a segunda
   * conferência, o {@code COMMIT} atrasado trocaria o HMAC da tentativa nova.
   */
  @Test
  void attemptThatLosesTheLeaseInTheFirstPhaseCommitsNothingAndDoesNotCall() throws Exception {
    String type = "test.late-prepare";
    Enqueued enqueued = jobs.enqueue(type);
    AtomicInteger calls = new AtomicInteger();
    Provider counting =
        (job, value) -> {
          calls.incrementAndGet();
          return Outcome.ACCEPTED;
        };
    JobRunner second =
        PhasedJobs.runner(
            otherPool,
            new ChallengeHandler(type, otherPool, HMAC_KEY, 5, counting) {
              @Override
              public EphemeralValue<String> prepare(Job job) {
                return EphemeralValue.of("second");
              }
            });
    JobRunner first =
        PhasedJobs.runner(
            pool,
            new ChallengeHandler(
                type,
                pool,
                HMAC_KEY,
                5,
                (job, value) -> {
                  throw new AssertionError("the late attempt called the provider");
                }) {
              @Override
              public EphemeralValue<String> prepare(Job job) throws Exception {
                // A tentativa 2 roda inteira, em outra thread, antes de a primeira fase da 1
                // gravar.
                jobs.rewind(job.id(), PhasedJobs.LEASE);
                try (ExecutorService other = Executors.newSingleThreadExecutor()) {
                  assertThat(other.submit(() -> second.runOnce(type)).get(20, TimeUnit.SECONDS))
                      .isEqualTo(1);
                }
                new JdbcTemplate(pool)
                    .update(
                        "UPDATE phases_test.challenge SET hmac = '\\x00' WHERE id = ?",
                        challengeOf(job));
                return EphemeralValue.of("first");
              }

              @Override
              public Duration prepareDeadline() {
                return WAITS_FOR_THE_OTHER_WORKER;
              }
            });

    assertThat(first.runOnce(type)).isEqualTo(1);

    assertThat(calls).hasValue(1);
    Challenge challenge = jobs.challenge(enqueued.challenge());
    assertThat(challenge.hmac()).as("gravação da tentativa atrasada").isNull();
    assertThat(challenge.recordedBy()).isEqualTo(2);
    assertThat(jobs.job(enqueued.job()).status()).isEqualTo("done");
  }

  /**
   * A tentativa 2 está na chamada, com o HMAC dela confirmado, quando a primeira fase atrasada da 1
   * termina. O job continua {@code running}: só o número da tentativa separa as duas.
   */
  @Test
  void lateFirstPhaseDoesNotReplaceTheRecordOfTheAttemptThatIsCalling() throws Exception {
    String type = "test.late-prepare-running";
    Enqueued enqueued = jobs.enqueue(type);
    CountDownLatch secondIsCalling = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    Map<Integer, String> delivered = new ConcurrentHashMap<>();
    JobRunner second =
        runnerOn(
            otherPool,
            type,
            (job, value) -> {
              delivered.put(job.attempt(), value);
              secondIsCalling.countDown();
              assertThat(release.await(60, TimeUnit.SECONDS)).isTrue();
              return Outcome.ACCEPTED;
            });
    ExecutorService other = Executors.newSingleThreadExecutor();
    try {
      List<Future<Integer>> secondRun = new CopyOnWriteArrayList<>();
      JobRunner first =
          PhasedJobs.runner(
              pool,
              new ChallengeHandler(
                  type,
                  pool,
                  HMAC_KEY,
                  5,
                  (job, value) -> {
                    delivered.put(job.attempt(), value);
                    return Outcome.REFUSED;
                  }) {
                @Override
                public EphemeralValue<String> prepare(Job job) throws Exception {
                  jobs.rewind(job.id(), PhasedJobs.LEASE);
                  secondRun.add(other.submit(() -> second.runOnce(type)));
                  assertThat(secondIsCalling.await(20, TimeUnit.SECONDS)).isTrue();
                  return super.prepare(job);
                }

                @Override
                public Duration prepareDeadline() {
                  return WAITS_FOR_THE_OTHER_WORKER;
                }
              });

      assertThat(first.runOnce(type)).isEqualTo(1);
      release.countDown();
      assertThat(secondRun.getFirst().get(30, TimeUnit.SECONDS)).isEqualTo(1);
    } finally {
      release.countDown();
      other.shutdownNow();
    }

    assertThat(delivered).containsOnlyKeys(2);
    Challenge challenge = jobs.challenge(enqueued.challenge());
    assertThat(challenge.hmac()).isEqualTo(ChallengeHandler.hmac(HMAC_KEY, delivered.get(2)));
    assertThat(challenge.status()).isEqualTo("accepted");
    assertThat(challenge.recordedBy()).isEqualTo(2);
  }

  /** Os três prazos do tratador de teste cabem no lease dos testes. */
  @Test
  void leaseOfTheTestTypeIsLongerThanItsDeadlines() {
    ChallengeHandler handler =
        new ChallengeHandler("test.lease", pool, HMAC_KEY, 5, (job, value) -> Outcome.ACCEPTED);
    Duration deadlines =
        handler.prepareDeadline().plus(handler.callDeadline()).plus(handler.applyDeadline());
    assertThat(PhasedJobs.LEASE).isGreaterThan(deadlines);
  }

  // Resultado e falha da chamada

  @Test
  void acceptedResultIsRecordedAndTheJobIsCompleted() throws Exception {
    Enqueued enqueued = runOnceWith("test.accepted", (job, value) -> Outcome.ACCEPTED);

    assertThat(jobs.challenge(enqueued.challenge()).status()).isEqualTo("accepted");
    assertThat(jobs.challenge(enqueued.challenge()).recordedBy()).isEqualTo(1);
    assertThat(jobs.job(enqueued.job()).status()).isEqualTo("done");
    assertThat(jobs.job(enqueued.job()).leaseUntil()).isNull();
  }

  @Test
  void refusedResultIsRecordedAndTheJobIsCompleted() throws Exception {
    Enqueued enqueued = runOnceWith("test.refused", (job, value) -> Outcome.REFUSED);

    assertThat(jobs.challenge(enqueued.challenge()).status()).isEqualTo("refused");
    assertThat(jobs.challenge(enqueued.challenge()).recordedBy()).isEqualTo(1);
    assertThat(jobs.job(enqueued.job()).status()).isEqualTo("done");
    assertThat(jobs.job(enqueued.job()).attempts()).isEqualTo(1);
  }

  @Test
  void exceptionOfTheCallReturnsTheJobToTheQueueWithBackoffAndRecordsNoResult() throws Exception {
    String type = "test.unavailable";
    Instant before = jobs.databaseNow();
    Enqueued enqueued =
        runOnceWith(
            type,
            (job, value) -> {
              throw new IOException("unavailable");
            });
    Instant after = jobs.databaseNow();

    JobRow row = jobs.job(enqueued.job());
    assertThat(row.status()).isEqualTo("pending");
    assertThat(row.attempts()).isEqualTo(1);
    assertThat(row.runAt())
        .isBetween(before.plus(PhasedJobs.BACKOFF), after.plus(PhasedJobs.BACKOFF));
    assertThat(row.lastError()).isEqualTo(IOException.class.getName());
    assertThat(jobs.challenge(enqueued.challenge()).status()).isEqualTo("pending");
    assertThat(jobs.challenge(enqueued.challenge()).recordedBy()).isZero();

    JobRunner recovered = runner(type, (job, value) -> Outcome.ACCEPTED);
    assertThat(recovered.runOnce(type)).as("antes do backoff").isZero();
    jobs.rewind(enqueued.job(), PhasedJobs.BACKOFF);
    assertThat(recovered.runOnce(type)).isEqualTo(1);
    assertThat(jobs.job(enqueued.job()).status()).isEqualTo("done");
    assertThat(jobs.job(enqueued.job()).attempts()).isEqualTo(2);
  }

  @Test
  void permanentFailureOfTheCallFailsTheJobAtOnceWithTheClassOfTheCause() throws Exception {
    Enqueued enqueued =
        runOnceWith(
            "test.permanent",
            (job, value) -> {
              throw new PermanentJobFailureException(new IOException("rejected"));
            });

    JobRow row = jobs.job(enqueued.job());
    assertThat(row.status()).isEqualTo("failed");
    assertThat(row.attempts()).isEqualTo(1);
    assertThat(row.lastError()).isEqualTo(IOException.class.getName());
    assertThat(jobs.challenge(enqueued.challenge()).recordedBy()).isZero();
  }

  @Test
  void failureOfTheFirstPhaseIsUndoneAndDoesNotCall() throws Exception {
    String type = "test.prepare-failure";
    Enqueued enqueued = jobs.enqueue(type);
    AtomicInteger calls = new AtomicInteger();
    JobRunner runner =
        PhasedJobs.runner(
            pool,
            new ChallengeHandler(
                type,
                pool,
                HMAC_KEY,
                5,
                (job, value) -> {
                  calls.incrementAndGet();
                  return Outcome.ACCEPTED;
                }) {
              @Override
              public EphemeralValue<String> prepare(Job job) throws Exception {
                super.prepare(job);
                throw new IllegalStateException("after the write");
              }
            });

    assertThat(runner.runOnce(type)).isEqualTo(1);

    assertThat(calls).hasValue(0);
    assertThat(jobs.challenge(enqueued.challenge()).hmac()).isNull();
    assertThat(jobs.job(enqueued.job()).status()).isEqualTo("pending");
  }

  /** A conclusão e o resultado são uma transação só: a falha ao gravar desfaz as duas. */
  @Test
  void failureOfTheLastPhaseUndoesTheCompletionAndRepeatsTheJob() throws Exception {
    String type = "test.apply-failure";
    Enqueued enqueued = jobs.enqueue(type);
    JobRunner runner =
        PhasedJobs.runner(
            pool,
            new ChallengeHandler(type, pool, HMAC_KEY, 5, (job, value) -> Outcome.ACCEPTED) {
              @Override
              public void apply(Job job, EphemeralValue<String> value, Outcome result) {
                super.apply(job, value, result);
                if (job.attempt() == 1) {
                  throw new IllegalStateException("after the write");
                }
              }
            });

    assertThat(runner.runOnce(type)).isEqualTo(1);
    assertThat(jobs.job(enqueued.job()).status()).isEqualTo("pending");
    assertThat(jobs.challenge(enqueued.challenge()).recordedBy()).isZero();

    jobs.rewind(enqueued.job(), PhasedJobs.BACKOFF);
    assertThat(runner.runOnce(type)).isEqualTo(1);
    assertThat(jobs.job(enqueued.job()).status()).isEqualTo("done");
    assertThat(jobs.challenge(enqueued.challenge()).recordedBy()).isEqualTo(2);
  }

  /** O prazo da última fase entra na conta do lease; o banco cancela o comando que passa dele. */
  @Test
  void lastPhaseIsCancelledAtItsDeadline() throws Exception {
    String type = "test.apply-deadline";
    Enqueued enqueued = jobs.enqueue(type);
    JobRunner runner =
        PhasedJobs.runner(
            pool,
            new ChallengeHandler(type, pool, HMAC_KEY, 5, (job, value) -> Outcome.ACCEPTED) {
              @Override
              public void apply(Job job, EphemeralValue<String> value, Outcome result) {
                super.apply(job, value, result);
                new JdbcTemplate(pool).execute("SELECT pg_sleep(120)");
              }
            });

    ExecutorService executor = Executors.newSingleThreadExecutor();
    try {
      assertThat(executor.submit(() -> runner.runOnce(type)).get(60, TimeUnit.SECONDS))
          .isEqualTo(1);
    } finally {
      executor.shutdownNow();
    }

    JobRow row = jobs.job(enqueued.job());
    assertThat(row.status()).isEqualTo("pending");
    assertThat(Class.forName(row.lastError())).isAssignableTo(DataAccessException.class);
    assertThat(jobs.challenge(enqueued.challenge()).recordedBy()).isZero();
  }

  /** O prepare que passa do prazo é cancelado no banco, desfeito e repetido, sem chamada. */
  @Test
  void firstPhaseIsCancelledAtItsDeadline() throws Exception {
    String type = "test.prepare-deadline";
    Enqueued enqueued = jobs.enqueue(type);
    AtomicInteger calls = new AtomicInteger();
    JobRunner runner =
        PhasedJobs.runner(
            pool,
            new ChallengeHandler(
                type,
                pool,
                HMAC_KEY,
                5,
                (job, value) -> {
                  calls.incrementAndGet();
                  return Outcome.ACCEPTED;
                }) {
              @Override
              public EphemeralValue<String> prepare(Job job) throws Exception {
                EphemeralValue<String> value = super.prepare(job);
                new JdbcTemplate(pool).execute("SELECT pg_sleep(120)");
                return value;
              }

              @Override
              public Duration prepareDeadline() {
                return Duration.ofSeconds(1);
              }
            });

    ExecutorService executor = Executors.newSingleThreadExecutor();
    try {
      assertThat(executor.submit(() -> runner.runOnce(type)).get(60, TimeUnit.SECONDS))
          .isEqualTo(1);
    } finally {
      executor.shutdownNow();
    }

    assertThat(calls).hasValue(0);
    JobRow row = jobs.job(enqueued.job());
    assertThat(row.status()).isEqualTo("pending");
    assertThat(Class.forName(row.lastError())).isAssignableTo(DataAccessException.class);
    assertThat(jobs.challenge(enqueued.challenge()).hmac()).isNull();
  }

  // Lote

  /** O segundo job do lote só é reivindicado depois do primeiro: o lease dele começa inteiro. */
  @Test
  void nextJobOfTheBatchIsStillPendingDuringTheCallOfTheFirst() throws Exception {
    String type = "test.batch";
    Enqueued first = jobs.enqueue(type);
    Enqueued second = jobs.enqueue(type);
    AtomicInteger pendingDuringTheFirst = new AtomicInteger();
    JobRunner runner =
        runner(
            type,
            (job, value) -> {
              if (job.id().equals(first.job())
                  && jobs.job(second.job()).status().equals("pending")) {
                pendingDuringTheFirst.incrementAndGet();
              }
              return Outcome.ACCEPTED;
            });

    assertThat(runner.runOnce(type)).isEqualTo(2);

    assertThat(pendingDuringTheFirst).hasValue(1);
    assertThat(jobs.job(second.job()).status()).isEqualTo("done");
  }

  // Apoio

  private static Enqueued runOnceWith(String type, Provider provider) throws SQLException {
    Enqueued enqueued = jobs.enqueue(type);
    assertThat(runner(type, provider).runOnce(type)).isEqualTo(1);
    return enqueued;
  }

  private static JobRunner runner(String type, Provider provider) {
    return runnerOn(pool, type, provider);
  }

  private static JobRunner runnerOn(HikariDataSource worker, String type, Provider provider) {
    return PhasedJobs.runner(worker, new ChallengeHandler(type, worker, HMAC_KEY, 5, provider));
  }
}
