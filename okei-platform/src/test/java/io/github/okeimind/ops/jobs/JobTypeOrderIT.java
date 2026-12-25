package io.github.okeimind.ops.jobs;

import static org.assertj.core.api.Assertions.assertThat;

import com.zaxxer.hikari.HikariDataSource;
import io.github.okeimind.db.MigratedPostgres;
import io.github.okeimind.ops.Job;
import io.github.okeimind.ops.JobHandler;
import io.github.okeimind.ops.TypedJobHandler;
import io.github.okeimind.ops.internal.jobs.JobRunner;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * O envio do código de uso único e um job longo de outro tipo, pendentes ao mesmo tempo na fila do
 * PostgreSQL. O tipo do job longo vem antes na ordem alfabética, e o job longo entra na fila antes.
 */
@Testcontainers
class JobTypeOrderIT {

  private static final String OTP = "notifications.send_otp";
  private static final String LONG = "anchors.long_job";
  private static final Duration LONG_WORK = Duration.ofMinutes(10);

  @Container private static final PostgreSQLContainer POSTGRES = MigratedPostgres.newContainer();

  private static PhasedJobs jobs;
  private static HikariDataSource pool;

  private final List<String> events = new ArrayList<>();

  @BeforeAll
  static void start() throws SQLException {
    jobs = new PhasedJobs(POSTGRES);
    pool = jobs.workerPool(1);
  }

  @AfterAll
  static void stop() {
    if (jobs != null) {
      jobs.close();
    }
  }

  @ParameterizedTest(name = "tratador do job longo registrado antes: {0}")
  @ValueSource(booleans = {true, false})
  void theOneTimeCodeEndsBeforeTheLongJobIsClaimed(boolean longJobFirst) throws Exception {
    UUID longJob = jobs.enqueue(LONG).job();
    UUID otp = jobs.enqueue(OTP).job();
    TypedJobHandler sendsOtp =
        handler(OTP, job -> events.add("otp, long job " + jobs.job(longJob).status()));
    TypedJobHandler longWork =
        handler(LONG, job -> events.add("long job, otp " + jobs.job(otp).status()));

    PhasedJobs.runner(
            pool, longJobFirst ? List.of(longWork, sendsOtp) : List.of(sendsOtp, longWork))
        .runOnce();

    assertThat(events).containsExactly("otp, long job pending", "long job, otp done");
    assertThat(jobs.job(longJob).status()).isEqualTo("done");
  }

  /** O limite declarado no guia: a ordem não interrompe o job que já começou. */
  @Test
  void theOneTimeCodeThatArrivesDuringTheLongJobWaitsForIt() throws Exception {
    MutableClock clock = new MutableClock(Instant.parse("2026-03-02T12:00:00Z"));
    Instant end = clock.instant().plus(LONG_WORK);
    CountDownLatch working = new CountDownLatch(1);
    UUID longJob = jobs.enqueue(LONG).job();
    JobRunner runner =
        PhasedJobs.runner(
            pool,
            List.of(
                handler(
                    LONG,
                    job -> {
                      events.add("long job");
                      working.countDown();
                      long giveUp = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
                      while (clock.instant().isBefore(end)) {
                        assertThat(System.nanoTime()).as("prazo do teste").isLessThan(giveUp);
                        Thread.sleep(10);
                      }
                    }),
                handler(OTP, job -> events.add("otp"))));
    ExecutorService executor = Executors.newSingleThreadExecutor();
    try {
      Future<Integer> pass = executor.submit(() -> runner.runOnce());
      assertThat(working.await(30, TimeUnit.SECONDS)).isTrue();
      UUID otp = jobs.enqueue(OTP).job();
      assertThat(jobs.job(otp).status()).isEqualTo("pending");

      clock.advance(LONG_WORK);

      assertThat(pass.get(30, TimeUnit.SECONDS)).isEqualTo(1);
      assertThat(jobs.job(longJob).status()).isEqualTo("done");
      assertThat(jobs.job(otp).status()).isEqualTo("pending");
      runner.runOnce();
      assertThat(jobs.job(otp).status()).isEqualTo("done");
      assertThat(events).containsExactly("long job", "otp");
    } finally {
      clock.advance(LONG_WORK);
      executor.shutdownNow();
    }
  }

  private interface Work {
    void run(Job job) throws Exception;
  }

  private static JobHandler handler(String type, Work work) {
    return new JobHandler() {
      @Override
      public String type() {
        return type;
      }

      @Override
      public void handle(Job job) throws Exception {
        work.run(job);
      }
    };
  }
}
