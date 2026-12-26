package io.github.okeimind.ops.jobs;

import static org.assertj.core.api.Assertions.assertThat;

import com.zaxxer.hikari.HikariDataSource;
import io.github.okeimind.db.MigratedPostgres;
import io.github.okeimind.ops.Job;
import io.github.okeimind.ops.JobHandler;
import io.github.okeimind.ops.internal.jobs.JobRunner;
import io.github.okeimind.ops.jobs.PhasedJobs.JobRow;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** A queda sem parada: ninguém devolve o lote, e o lease vencido é o único caminho de volta. */
@Testcontainers
class JobReleaseCrashIT {

  private static final String TYPE = "tests.crash";

  @Container private static final PostgreSQLContainer POSTGRES = MigratedPostgres.newContainer();

  private static PhasedJobs jobs;
  private static HikariDataSource pool;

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

  @Test
  void aCrashSpendsTheAttemptUntilTheJobFailsWithTheExpiredLease() throws Exception {
    List<UUID> batch = new ArrayList<>();
    for (int i = 0; i < 3; i++) {
      batch.add(jobs.enqueue(TYPE).job());
    }
    CountingStore store = new CountingStore(pool);

    for (int attempt = 1; attempt <= PhasedJobs.MAX_ATTEMPTS; attempt++) {
      runUntilTheThreadDies(PhasedJobs.runner(store, pool, List.of(crashing())));

      for (UUID job : batch) {
        JobRow row = jobs.job(job);
        assertThat(row.status()).isEqualTo("running");
        assertThat(row.leaseUntil()).isNotNull();
        assertThat(row.attempts()).as("a tentativa gasta continua gasta").isEqualTo(attempt);
      }
      assertThat(PhasedJobs.runner(pool, counting(new ArrayList<>())).runOnce())
          .as("o lease ainda vale")
          .isZero();
      for (UUID job : batch) {
        jobs.rewind(job, PhasedJobs.LEASE.plusSeconds(1));
      }
    }

    List<UUID> handled = new ArrayList<>();
    assertThat(PhasedJobs.runner(pool, counting(handled)).runOnce()).isEqualTo(batch.size());
    assertThat(handled).isEmpty();
    for (UUID job : batch) {
      assertThat(jobs.job(job).status()).isEqualTo("failed");
      assertThat(jobs.job(job).lastError()).isEqualTo("lease expired");
    }
    assertThat(store.releases()).isEmpty();
  }

  private static JobHandler crashing() {
    return handler(job -> {
      throw new SimulatedCrash();
    });
  }

  private static JobHandler counting(List<UUID> handled) {
    return handler(job -> handled.add(job.id()));
  }

  private static JobHandler handler(Consumer<Job> work) {
    return new JobHandler() {
      @Override
      public String type() {
        return TYPE;
      }

      @Override
      public void handle(Job job) {
        work.accept(job);
      }
    };
  }

  private static void runUntilTheThreadDies(JobRunner runner) throws InterruptedException {
    AtomicReference<Throwable> death = new AtomicReference<>();
    Thread thread = new Thread(() -> runner.runOnce(TYPE), "batch-crash");
    thread.setUncaughtExceptionHandler((dead, error) -> death.set(error));
    thread.start();
    thread.join(TimeUnit.SECONDS.toMillis(60));
    assertThat(thread.isAlive()).isFalse();
    assertThat(death.get()).isInstanceOf(SimulatedCrash.class);
  }

  /** Um {@link Error} atravessa o laço como a morte do processo: ninguém grava falha. */
  private static final class SimulatedCrash extends Error {
    private SimulatedCrash() {
      super("simulated crash", null, false, false);
    }
  }
}
