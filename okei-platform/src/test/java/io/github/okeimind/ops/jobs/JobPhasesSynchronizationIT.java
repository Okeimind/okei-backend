package io.github.okeimind.ops.jobs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.zaxxer.hikari.HikariDataSource;
import io.github.okeimind.db.MigratedPostgres;
import io.github.okeimind.ops.EphemeralValue;
import io.github.okeimind.ops.Job;
import io.github.okeimind.ops.PhasedJobHandler;
import io.github.okeimind.ops.internal.jobs.JobRunner;
import io.github.okeimind.ops.jobs.PhasedJobs.Enqueued;
import io.github.okeimind.ops.jobs.PhasedJobs.JobRow;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.sql.SQLException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Exceção que sobe do {@code COMMIT} de uma fase, lançada num {@code afterCommit}: só a classe dela
 * chega ao log, à fila e ao agendador. O valor da primeira fase está na mensagem da exceção, na da
 * causa e na da causa da causa, e é procurado em todos os loggers, com {@code TRACE} ligado, em
 * todas as linhas do banco e no que sai do laço. A regra de build proíbe o registro num tratador da
 * aplicação; o deste teste registra para mostrar o que o laço faz com a exceção.
 */
@Testcontainers
class JobPhasesSynchronizationIT {

  private static final SecureRandom RANDOM = new SecureRandom();

  @Container private static final PostgreSQLContainer POSTGRES = MigratedPostgres.newContainer();

  private static PhasedJobs jobs;
  private static HikariDataSource pool;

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

  /** O que o {@code afterCommit} lança, com o canário em três níveis. */
  enum Failure {
    UNCHECKED(IllegalStateException.class),
    /** Verificada, lançada sem declarar: também não é {@link RuntimeException}. */
    CHECKED(IOException.class),
    ERROR(AssertionError.class);

    private final Class<? extends Throwable> type;

    Failure(Class<? extends Throwable> type) {
      this.type = type;
    }

    Throwable with(String canary) {
      Throwable root = new UnsupportedOperationException("root cause with " + canary);
      Throwable cause = new IllegalArgumentException("cause with " + canary, root);
      String message = "after commit with " + canary;
      return switch (this) {
        case UNCHECKED -> new IllegalStateException(message, cause);
        case CHECKED -> new IOException(message, cause);
        case ERROR -> new AssertionError(message, cause);
      };
    }
  }

  /** Na primeira fase: o que ela gravou fica, a chamada não acontece e a falha é técnica. */
  @ParameterizedTest
  @EnumSource(Failure.class)
  void failureAfterTheFirstCommitLeavesOnlyItsClass(Failure failure) throws Exception {
    Run run = run("prepare", failure);

    assertThat(run.handler.calls).hasValue(0);
    assertThat(jobs.challenge(run.enqueued.challenge()).hmac()).as("COMMIT").isNotNull();
    JobRow row = jobs.job(run.enqueued.job());
    if (failure == Failure.ERROR) {
      // Como numa queda: o job fica com o lease até ele vencer.
      assertThat(row.status()).isEqualTo("running");
      assertThat(row.leaseUntil()).isNotNull();
      assertThat(row.lastError()).isNull();
    } else {
      assertThat(row.status()).isEqualTo("pending");
      assertThat(row.lastError()).isEqualTo(failure.type.getName());
      assertThat(row.runAt()).isAfter(jobs.databaseNow());
    }
    assertOnlyTheClassIsSeen(run, failure);
  }

  /** Na terceira fase: o job já foi concluído no mesmo {@code COMMIT}, e a falha não o reabre. */
  @ParameterizedTest
  @EnumSource(Failure.class)
  void failureAfterTheLastCommitLeavesOnlyItsClassAndTheJobDone(Failure failure) throws Exception {
    Run run = run("apply", failure);

    assertThat(run.handler.calls).hasValue(1);
    assertThat(jobs.challenge(run.enqueued.challenge()).status()).isEqualTo("accepted");
    JobRow row = jobs.job(run.enqueued.job());
    assertThat(row.status()).isEqualTo("done");
    assertThat(row.lastError()).isNull();
    assertOnlyTheClassIsSeen(run, failure);
  }

  private record Run(
      Enqueued enqueued,
      SynchronizedHandler handler,
      @Nullable Throwable thrown,
      List<String> logged) {}

  private static Run run(String phase, Failure failure) throws SQLException {
    String type = "test.sync-" + phase + "-" + failure.name().toLowerCase(java.util.Locale.ROOT);
    Enqueued enqueued = jobs.enqueue(type);
    SynchronizedHandler handler = new SynchronizedHandler(type, phase, failure);
    JobRunner runner = PhasedJobs.runner(pool, handler);
    try (DebugLogs logs = DebugLogs.startWithEveryLogger()) {
      Throwable thrown = catchThrowable(() -> runner.runOnce(type));
      return new Run(enqueued, handler, thrown, logs.events());
    }
  }

  private static void assertOnlyTheClassIsSeen(Run run, Failure failure) throws SQLException {
    String canary = run.handler.canary;
    // Controles: a captura vê o SQL do tratador e a linha do laço com a classe.
    assertThat(run.logged).anyMatch(event -> event.contains("UPDATE phases_test.challenge"));
    assertThat(run.logged)
        .anyMatch(event ->
            event.contains(run.enqueued.job().toString())
                && event.contains(failure.type.getName()));
    assertThat(run.logged.stream().anyMatch(event -> event.contains(canary)))
        .as("canário no log")
        .isFalse();

    String rows = jobs.everyRow();
    assertThat(rows).contains(run.enqueued.job().toString());
    assertThat(rows.contains(canary)).as("canário no banco").isFalse();

    if (failure == Failure.ERROR) {
      assertThat(run.thrown)
          .isInstanceOf(Error.class)
          .hasMessage("job phase ended with " + failure.type.getName())
          .hasNoCause();
      StringWriter text = new StringWriter();
      run.thrown.printStackTrace(new PrintWriter(text, true));
      assertThat(text.toString()).doesNotContain(canary);
    } else {
      assertThat(run.thrown).isNull();
    }
  }

  /** Registra, na fase dada, uma sincronização cujo {@code afterCommit} lança. */
  private static final class SynchronizedHandler implements PhasedJobHandler<String, String> {

    private final String canary = "canary" + HexFormat.of().formatHex(random());
    private final AtomicInteger calls = new AtomicInteger();
    private final JdbcTemplate jdbc = new JdbcTemplate(pool);
    private final String type;
    private final String phase;
    private final Failure failure;

    SynchronizedHandler(String type, String phase, Failure failure) {
      this.type = type;
      this.phase = phase;
      this.failure = failure;
    }

    @Override
    public String type() {
      return type;
    }

    @Override
    public EphemeralValue<String> prepare(Job job) {
      jdbc.update(
          "UPDATE phases_test.challenge SET hmac = ? WHERE id = ?",
          "hmac".getBytes(StandardCharsets.US_ASCII),
          ChallengeHandler.challengeOf(job));
      failAfterCommitOf("prepare");
      return EphemeralValue.of(canary);
    }

    @Override
    public String call(Job job, EphemeralValue<String> value) {
      calls.incrementAndGet();
      return "accepted";
    }

    @Override
    public void apply(Job job, EphemeralValue<String> value, String result) {
      jdbc.update(
          "UPDATE phases_test.challenge SET status = ? WHERE id = ?",
          result,
          ChallengeHandler.challengeOf(job));
      failAfterCommitOf("apply");
    }

    private void failAfterCommitOf(String current) {
      if (!phase.equals(current)) {
        return;
      }
      TransactionSynchronizationManager.registerSynchronization(
          new TransactionSynchronization() {
            @Override
            public void afterCommit() {
              throwUndeclared(failure.with(canary));
            }
          });
    }

    @Override
    public Duration callDeadline() {
      return Duration.ofSeconds(30);
    }

    @Override
    public Duration applyDeadline() {
      return Duration.ofSeconds(5);
    }
  }

  private static byte[] random() {
    byte[] bytes = new byte[16];
    RANDOM.nextBytes(bytes);
    return bytes;
  }

  @SuppressWarnings("unchecked")
  private static <E extends Throwable> void throwUndeclared(Throwable failure) throws E {
    throw (E) failure;
  }
}
