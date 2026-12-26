package io.github.okeimind.ops.jobs;

import static org.assertj.core.api.Assertions.assertThat;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.github.okeimind.db.MigratedPostgres;
import io.github.okeimind.ops.internal.jobs.JobRunner;
import io.github.okeimind.ops.internal.jobs.JobStore;
import io.github.okeimind.ops.jobs.ChallengeHandler.Outcome;
import io.github.okeimind.ops.jobs.PhasedJobs.Enqueued;
import io.github.okeimind.shared.PoolTimeouts;
import io.github.okeimind.testing.CommitFreezingProxy;
import io.github.okeimind.testing.CommitFreezingProxy.Commit;
import java.io.IOException;
import java.security.SecureRandom;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * O {@code COMMIT} da terceira fase sem resposta, sobre o PostgreSQL com as migrações reais: a
 * conexão congela no comando, com ele entregue ou perdido. Nos dois casos o job não vira {@code
 * failed}, a tentativa não volta ao banco, e o efeito do tratador existe uma vez só. O pool tem um
 * prazo de resposta curto, para o teste não esperar o de produção.
 */
@Testcontainers
class JobCommitUnknownIT {

  private static final Duration SOCKET = Duration.ofSeconds(3);

  @Container private static final PostgreSQLContainer POSTGRES = MigratedPostgres.newContainer();

  private static PhasedJobs jobs;

  private final byte[] hmacKey = new byte[32];
  private final AtomicInteger calls = new AtomicInteger();
  private CommitFreezingProxy proxy;
  private HikariDataSource worker;

  @BeforeEach
  void workerBehindTheProxy() throws SQLException, IOException {
    if (jobs == null) {
      jobs = new PhasedJobs(POSTGRES);
    }
    new SecureRandom().nextBytes(hmacKey);
    proxy =
        new CommitFreezingProxy(
            POSTGRES.getHost(), POSTGRES.getMappedPort(PostgreSQLContainer.POSTGRESQL_PORT));
    HikariConfig config = new HikariConfig();
    config.setJdbcUrl(proxy.jdbcUrl(POSTGRES.getDatabaseName()));
    config.setUsername("app_worker");
    config.setPassword(jobs.workerPassword());
    config.setMaximumPoolSize(2);
    // Sem conexão parada, toda conexão nova é um pedido de alguém.
    config.setMinimumIdle(0);
    new PoolTimeouts(Duration.ofSeconds(2), SOCKET, Duration.ofSeconds(3)).applyTo(config);
    worker = new HikariDataSource(config);
  }

  @AfterEach
  void closeTheWorker() throws IOException {
    worker.close();
    proxy.close();
  }

  @Test
  void commitThatEnteredLeavesTheJobDoneAndTheAttemptIsNotRepeated() throws Exception {
    String type = "test.commit-entered";
    Enqueued enqueued = jobs.enqueue(type);

    runWithTheLastCommitFrozen(type, Commit.DELIVERED);

    assertThat(jobs.job(enqueued.job()).status()).isEqualTo("done");
    assertRecordedBy(enqueued.challenge(), 1);

    // Nem na hora, nem depois do lease, há o que repetir.
    assertThat(runner(type, () -> {}).runOnce(type)).isZero();
    jobs.rewind(enqueued.job(), PhasedJobs.LEASE.plusSeconds(1));
    assertThat(runner(type, () -> {}).runOnce(type)).isZero();
    assertThat(calls).hasValue(1);
    assertRecordedBy(enqueued.challenge(), 1);
  }

  @Test
  void commitThatWasLostLeavesTheJobToTheLeaseAndItFinishesOnce() throws Exception {
    String type = "test.commit-lost";
    Enqueued enqueued = jobs.enqueue(type);

    runWithTheLastCommitFrozen(type, Commit.LOST);

    var left = jobs.job(enqueued.job());
    assertThat(left.status()).isEqualTo("running");
    assertThat(left.attempts()).isEqualTo(1);
    assertThat(left.lastError()).isNull();
    assertThat(jobs.challenge(enqueued.challenge()).status()).isEqualTo("pending");

    assertThat(runner(type, () -> {}).runOnce(type)).as("com o lease valendo").isZero();
    jobs.rewind(enqueued.job(), PhasedJobs.LEASE.plusSeconds(1));
    assertThat(runner(type, () -> {}).runOnce(type)).isEqualTo(1);

    var finished = jobs.job(enqueued.job());
    assertThat(finished.status()).isEqualTo("done");
    assertThat(finished.attempts()).isEqualTo(2);
    assertRecordedBy(enqueued.challenge(), 2);
  }

  /** A tentativa volta no prazo de resposta e não abre conexão nem empresta outra depois dele. */
  private void runWithTheLastCommitFrozen(String type, Commit commit) throws Exception {
    long[] calledAt = new long[1];
    int[] openedBefore = new int[1];
    JobRunner runner =
        runner(
            type,
            () -> {
              calledAt[0] = System.nanoTime();
              openedBefore[0] = proxy.connectionsOpened();
              proxy.freezeNext(commit);
            });

    assertThat(runner.runOnce(type)).isEqualTo(1);
    Duration elapsed = Duration.ofNanos(System.nanoTime() - calledAt[0]);

    assertThat(proxy.awaitFrozen(1)).isTrue();
    assertThat(elapsed).isBetween(SOCKET.minusMillis(200), SOCKET.multipliedBy(2));
    // A segunda fase não segura conexão: a terceira reusa a que voltou ao pool.
    assertThat(proxy.connectionsOpened()).isEqualTo(openedBefore[0]);
  }

  /** Lote de um: num maior, o laço abre conexão para pedir o próximo job, e ela não é deste. */
  private JobRunner runner(String type, Runnable whileCalling) {
    ChallengeHandler handler =
        new ChallengeHandler(
            type,
            worker,
            hmacKey,
            5,
            (job, value) -> {
              calls.incrementAndGet();
              whileCalling.run();
              return Outcome.ACCEPTED;
            });
    return PhasedJobs.runner(new JobStore(worker), worker, List.of(handler), 1);
  }

  private static void assertRecordedBy(UUID challenge, int attempt) throws SQLException {
    var recorded = jobs.challenge(challenge);
    assertThat(recorded.status()).isEqualTo("accepted");
    assertThat(recorded.recordedBy()).isEqualTo(attempt);
  }
}
