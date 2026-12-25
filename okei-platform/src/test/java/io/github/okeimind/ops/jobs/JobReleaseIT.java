package io.github.okeimind.ops.jobs;

import static org.assertj.core.api.Assertions.assertThat;

import com.zaxxer.hikari.HikariDataSource;
import io.github.okeimind.db.MigratedPostgres;
import io.github.okeimind.ops.Job;
import io.github.okeimind.ops.JobHandler;
import io.github.okeimind.ops.internal.jobs.RunnerLogs;
import io.github.okeimind.ops.jobs.PhasedJobs.Enqueued;
import io.github.okeimind.ops.jobs.QueueSessions.Claim;
import io.github.okeimind.ops.jobs.QueueSessions.State;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** A função {@code release_job}: o que ela muda, o que ela recusa e a barreira do token. */
@Testcontainers
class JobReleaseIT {

  @Container private static final PostgreSQLContainer POSTGRES = MigratedPostgres.newContainer();

  @Container
  private static final PostgreSQLContainer WITH_CHALLENGES = MigratedPostgres.newContainer();

  private static final AtomicInteger SEQUENCE = new AtomicInteger();

  private static QueueSessions queue;
  private static PhasedJobs jobs;
  private static HikariDataSource pool;

  @BeforeAll
  static void start() throws SQLException {
    queue = new QueueSessions(POSTGRES);
    jobs = new PhasedJobs(WITH_CHALLENGES);
    pool = jobs.workerPool(2);
  }

  @AfterAll
  static void close() throws SQLException {
    if (queue != null) {
      queue.close();
    }
    if (jobs != null) {
      jobs.close();
    }
  }

  private static String nextType() {
    return "tests.release-" + SEQUENCE.incrementAndGet();
  }

  /** A linha inteira volta a ser a de antes da reivindicação, inclusive a vez e o último erro. */
  @ParameterizedTest(name = "tentativas anteriores: {0}")
  @ValueSource(ints = {0, 3})
  void theRightTokenUndoesTheClaim(int attempts) throws SQLException {
    String type = nextType();
    UUID job = queue.enqueue(type, attempts, "java.lang.IllegalStateException");
    String before = queue.row(job);
    try (Connection worker = queue.worker()) {
      Claim first = QueueSessions.claimOne(worker, type);
      assertThat(first.attempt()).isEqualTo(attempts + 1);

      assertThat(QueueSessions.release(worker, job, first.token())).isTrue();

      assertThat(queue.row(job)).isEqualTo(before);
      Claim again = QueueSessions.claimOne(worker, type);
      assertThat(again.attempt()).isEqualTo(first.attempt());
      assertThat(again.token()).isNotEqualTo(first.token());
      assertThat(QueueSessions.release(worker, job, first.token())).as("token antigo").isFalse();
    }
  }

  @Test
  void aWrongTokenChangesNothing() throws SQLException {
    String type = nextType();
    String otherType = nextType();
    UUID job = queue.enqueue(type, 0, "java.lang.IllegalStateException");
    UUID other = queue.enqueue(otherType, 0, null);
    try (Connection worker = queue.worker()) {
      Claim claim = QueueSessions.claimOne(worker, type);
      Claim otherClaim = QueueSessions.claimOne(worker, otherType);
      String before = queue.row(job);
      String otherBefore = queue.row(other);

      assertThat(QueueSessions.release(worker, job, UUID.randomUUID())).isFalse();
      assertThat(QueueSessions.release(worker, job, null)).isFalse();
      assertThat(QueueSessions.release(worker, job, otherClaim.token())).isFalse();
      assertThat(QueueSessions.release(worker, other, claim.token())).isFalse();

      assertThat(queue.row(job)).isEqualTo(before);
      assertThat(queue.row(other)).isEqualTo(otherBefore);
      assertThat(QueueSessions.release(worker, job, claim.token())).isTrue();
    }
  }

  @Test
  void attemptsNeverGoBelowZero() throws SQLException {
    String type = nextType();
    UUID job = queue.enqueue(type, 0, null);
    try (Connection worker = queue.worker()) {
      Claim claim = QueueSessions.claimOne(worker, type);
      queue.update("UPDATE public.job SET attempts = 0 WHERE id = '" + job + "'");

      assertThat(QueueSessions.release(worker, job, claim.token())).isTrue();
    }
    assertThat(queue.state(job)).isEqualTo(new State("pending", 0, null));
  }

  /** Com o token certo: sem contexto, no escopo da organização e no de outra conta. */
  @Test
  void onlyTheAccountOfTheJobReleasesIt() throws SQLException {
    String type = nextType();
    UUID job = queue.enqueue(type, 0, null);
    try (Connection worker = queue.worker()) {
      Claim claim = QueueSessions.claimOne(worker, type);
      String before = queue.row(job);

      assertThat(QueueSessions.call(worker, "release_job(?, ?)", job, claim.token())).isFalse();
      assertThat(
              QueueSessions.inScope(worker, "org", null, "release_job(?, ?)", job, claim.token()))
          .isFalse();
      assertThat(
              QueueSessions.inScope(
                  worker,
                  "account",
                  QueueSessions.SIBLING_ACCOUNT,
                  "release_job(?, ?)",
                  job,
                  claim.token()))
          .isFalse();

      assertThat(queue.row(job)).isEqualTo(before);
      assertThat(QueueSessions.release(worker, job, claim.token())).isTrue();
    }
  }

  /** O job que outra instância reivindicou depois do vencimento segue com ela até o fim. */
  @Test
  void theJobReclaimedByAnotherInstanceStaysWithIt() throws SQLException {
    String type = nextType();
    UUID job = queue.enqueue(type, 0, null);
    try (Connection first = queue.worker();
        Connection second = queue.worker()) {
      Claim old = QueueSessions.claimOne(first, type);
      queue.expireLease(job);
      Claim current = QueueSessions.claimOne(second, type);
      String before = queue.row(job);

      assertThat(QueueSessions.release(first, job, old.token())).isFalse();

      assertThat(queue.row(job)).isEqualTo(before);
      assertThat(queue.state(job)).isEqualTo(new State("running", 2, current.token()));
      assertThat(QueueSessions.complete(second, current)).isTrue();
      assertThat(QueueSessions.complete(second, current)).isFalse();
    }
    assertThat(queue.state(job)).isEqualTo(new State("done", 2, null));
  }

  /** O lease venceu e ninguém reivindicou o job: o token ainda é o da linha. */
  @Test
  void anExpiredLeaseThatNobodyTookIsStillReleased() throws SQLException {
    String type = nextType();
    UUID job = queue.enqueue(type, 0, null);
    try (Connection worker = queue.worker()) {
      Claim claim = QueueSessions.claimOne(worker, type);
      queue.expireLease(job);

      assertThat(QueueSessions.release(worker, job, claim.token())).isTrue();
    }
    assertThat(queue.state(job)).isEqualTo(new State("pending", 0, null));
  }

  @ParameterizedTest(name = "{0}")
  @ValueSource(
      strings = {
        "complete_job(?, ?, clock_timestamp())",
        "reschedule_job(?, ?, interval '1 hour', 'java.lang.IllegalStateException')",
        "fail_job(?, ?, clock_timestamp(), 'java.lang.IllegalStateException')"
      })
  void aFinishedJobIsNotReleased(String transition) throws SQLException {
    String type = nextType();
    UUID job = queue.enqueue(type, 0, null);
    try (Connection worker = queue.worker()) {
      Claim claim = QueueSessions.claimOne(worker, type);
      assertThat(QueueSessions.inAccount(worker, transition, job, claim.token())).isTrue();
      String before = queue.row(job);

      assertThat(QueueSessions.release(worker, job, claim.token())).isFalse();
      assertThat(QueueSessions.release(worker, job, null)).isFalse();

      assertThat(queue.row(job)).isEqualTo(before);
    }
  }

  /**
   * O job começado e devolvido por engano, com o tratador em curso: a conclusão com o token antigo
   * é recusada, o que ele gravou some, e a execução seguinte grava uma vez.
   */
  @Test
  void aStartedJobReleasedByMistakeDoesNotFinish() throws SQLException {
    String type = nextType();
    Enqueued enqueued = jobs.enqueue(type);
    AtomicInteger runs = new AtomicInteger();
    JobHandler handler =
        new JobHandler() {
          @Override
          public String type() {
            return type;
          }

          @Override
          public void handle(Job job) throws Exception {
            int run = runs.incrementAndGet();
            assertThat(
                    new JdbcTemplate(pool)
                        .update(
                            "UPDATE phases_test.challenge SET recorded_by = ? WHERE id = ?",
                            run,
                            enqueued.challenge()))
                .isEqualTo(1);
            if (run == 1) {
              assertThat(jobs.releaseWithTheRightToken(job.id())).isTrue();
            }
          }
        };

    List<String> lines;
    try (RunnerLogs captured = RunnerLogs.start()) {
      assertThat(PhasedJobs.runner(pool, handler).runOnce()).isEqualTo(1);
      lines = captured.lines();
    }

    assertThat(runs).hasValue(1);
    assertThat(jobs.challenge(enqueued.challenge()).recordedBy()).as("desfeito").isZero();
    assertThat(jobs.job(enqueued.job()).status()).isEqualTo("pending");
    assertThat(jobs.job(enqueued.job()).attempts()).isZero();
    assertThat(lines)
        .filteredOn(line -> line.contains(enqueued.job().toString()))
        .singleElement()
        .asString()
        .contains("lost its lease before finishing", type);

    assertThat(PhasedJobs.runner(pool, handler).runOnce()).isEqualTo(1);
    assertThat(PhasedJobs.runner(pool, handler).runOnce()).isZero();
    assertThat(runs).hasValue(2);
    assertThat(jobs.challenge(enqueued.challenge()).recordedBy()).isEqualTo(2);
    assertThat(jobs.job(enqueued.job()).status()).isEqualTo("done");
    assertThat(jobs.job(enqueued.job()).attempts()).isEqualTo(1);
  }
}
