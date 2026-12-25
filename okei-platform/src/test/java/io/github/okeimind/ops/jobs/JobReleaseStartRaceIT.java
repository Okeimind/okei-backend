package io.github.okeimind.ops.jobs;

import static org.assertj.core.api.Assertions.assertThat;

import com.zaxxer.hikari.HikariDataSource;
import io.github.okeimind.db.MigratedPostgres;
import io.github.okeimind.ops.Job;
import io.github.okeimind.ops.JobHandler;
import io.github.okeimind.ops.internal.jobs.JobLoops;
import io.github.okeimind.ops.jobs.PhasedJobs.JobRow;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.RepetitionInfo;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * O laço começa os jobs do lote enquanto a parada os devolve. Cada job tem um destino só: rodou uma
 * vez e ninguém o devolveu, ou foi devolvido uma vez e não rodou.
 */
@Testcontainers
class JobReleaseStartRaceIT {

  private static final int REPETITIONS = 1_000;
  private static final int BATCH = 2;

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

  @RepeatedTest(3)
  void eachJobEitherRunsOrGoesBack(RepetitionInfo round) throws Exception {
    int ran = 0;
    int released = 0;
    try (ExecutorService stopping = Executors.newSingleThreadExecutor()) {
      for (int i = 0; i < REPETITIONS; i++) {
        String type = "tests.race-" + round.getCurrentRepetition() + "-" + i;
        List<UUID> batch = new ArrayList<>();
        for (int job = 0; job < BATCH; job++) {
          batch.add(jobs.enqueue(type).job());
        }
        List<UUID> handled = new CopyOnWriteArrayList<>();
        CountingStore store = new CountingStore(pool);

        JobLoops.startWhileReleasing(
            PhasedJobs.runner(store, pool, List.of(handler(type, handled))), stopping);

        List<UUID> destinations = new ArrayList<>(handled);
        destinations.addAll(store.releases());
        assertThat(destinations)
            .as("um destino por job")
            .containsExactlyInAnyOrderElementsOf(batch);
        for (UUID job : handled) {
          assertState(job, "done", 1);
        }
        for (UUID job : store.releases()) {
          assertState(job, "pending", 0);
        }
        ran += handled.size();
        released += store.releases().size();
      }
    }
    assertThat(ran).as("a corrida teve os dois destinos").isPositive();
    assertThat(released).as("a corrida teve os dois destinos").isPositive();
  }

  private static void assertState(UUID job, String status, int attempts) throws SQLException {
    JobRow row = jobs.job(job);
    assertThat(row.status()).isEqualTo(status);
    assertThat(row.attempts()).isEqualTo(attempts);
    assertThat(row.leaseUntil()).isNull();
  }

  private static JobHandler handler(String type, List<UUID> handled) {
    return new JobHandler() {
      @Override
      public String type() {
        return type;
      }

      @Override
      public void handle(Job job) {
        handled.add(job.id());
      }
    };
  }
}
