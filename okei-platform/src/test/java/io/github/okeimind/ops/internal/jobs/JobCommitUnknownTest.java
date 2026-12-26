package io.github.okeimind.ops.internal.jobs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.github.okeimind.ops.EphemeralValue;
import io.github.okeimind.ops.Job;
import io.github.okeimind.ops.JobHandler;
import io.github.okeimind.ops.JobPayload;
import io.github.okeimind.ops.PhasedJobHandler;
import io.github.okeimind.ops.TypedJobHandler;
import io.github.okeimind.ops.internal.jobs.JobStore.ClaimedJob;
import io.github.okeimind.ops.internal.jobs.JobStore.StoredJob;
import io.github.okeimind.tenancy.TenantContext;
import io.github.okeimind.tenancy.TenantScope;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.datasource.AbstractDataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * O {@code COMMIT} sem resposta, com o gerenciador de transação real e uma conexão falsa: o laço
 * não encerra, não reagenda e não abre outra conexão para o job.
 */
class JobCommitUnknownTest {

  private static final String TYPE = "test.commit-unknown";

  private final UUID id = UUID.randomUUID();
  private final String canary = "canary-" + UUID.randomUUID();
  private final JobStore store = mock(JobStore.class);
  private final List<String> steps = new ArrayList<>();
  private final ListAppender<ILoggingEvent> log = new ListAppender<>();

  /** Falha do próximo {@code COMMIT} depois de {@code commitsBefore} que passam. */
  private @Nullable SQLException commitFailure;

  private int commitsBefore;

  @BeforeEach
  void oneJob() {
    log.start();
    logger().addAppender(log);
    when(store.claim(eq(TYPE), anyInt(), any()))
        .thenReturn(
            List.of(
                new ClaimedJob(
                    id,
                    TYPE,
                    UUID.randomUUID(),
                    UUID.randomUUID(),
                    "production",
                    1,
                    UUID.randomUUID())))
        .thenReturn(List.of());
    when(store.find(id))
        .thenReturn(Optional.of(new StoredJob(TYPE, JobPayload.empty(), "running", 1, 1)));
    when(store.complete(any(), any())).thenReturn(true);
    when(store.fail(any(), any(), any())).thenReturn(true);
  }

  @AfterEach
  void stopListening() {
    logger().detachAppender(log);
  }

  /** A última tentativa, em que a falha comum encerraria o job. */
  @ParameterizedTest
  @NullSource
  @ValueSource(strings = {"08006", "08003", "57P01", "40003"})
  void commitWithoutAnswerLeavesTheJobAlone(@Nullable String state) {
    commitFailure = new SQLException("no answer " + canary, state);

    runner(new SingleHandler()).runOnce(TYPE);

    assertThat(stepsWithoutRollback()).containsExactly("open", "handle", "commit");
    assertLeftAlone();
  }

  @Test
  void lastPhaseWithoutAnswerLeavesTheJobAlone() {
    commitsBefore = 1;
    commitFailure = new SQLException("no answer " + canary, "08006");

    runner(new ThreePhases()).runOnce(TYPE);

    assertThat(steps)
        .containsExactly(
            "open", "prepare", "commit", "call", "open", "apply", "commit", "rollback");
    assertLeftAlone();
  }

  /** Sem saber se o registro da primeira fase entrou, a chamada externa não sai. */
  @Test
  void firstPhaseWithoutAnswerDoesNotReachTheCall() {
    commitFailure = new SQLException("no answer " + canary, "08006");

    runner(new ThreePhases()).runOnce(TYPE);

    assertThat(steps).containsExactly("open", "prepare", "commit", "rollback");
    assertLeftAlone();
  }

  /** O servidor respondeu que desfez: a falha é a de sempre, com registro na fila. */
  @ParameterizedTest
  @ValueSource(strings = {"23503", "40001", "25P02"})
  void commitRefusedByTheServerIsRecordedAsAFailure(String state) {
    commitFailure = new SQLException("refused " + canary, state);

    runner(new SingleHandler()).runOnce(TYPE);

    assertThat(stepsWithoutRollback())
        .containsExactly("open", "handle", "commit", "open", "commit");
    verify(store).fail(any(), any(), any());
  }

  /** A conexão que cai antes do {@code COMMIT} não deixa dúvida: nada entrou. */
  @Test
  void connectionLostBeforeTheCommitIsRecordedAsAFailure() {
    SingleHandler handler = new SingleHandler();
    handler.failure = new IllegalStateException(new SQLException("lost " + canary, "08006"));

    runner(handler).runOnce(TYPE);

    assertThat(steps).containsExactly("open", "handle", "rollback", "open", "commit");
    verify(store).fail(any(), any(), eq(IllegalStateException.class.getName()));
  }

  /** O {@code COMMIT} foi confirmado: a conexão que cai depois dele não o torna desconhecido. */
  @Test
  void connectionLostAfterAConfirmedCommitIsRecordedAsAFailure() {
    SingleHandler handler = new SingleHandler();
    handler.failureAfterCommit =
        new IllegalStateException(new SQLException("lost " + canary, "08006"));

    runner(handler).runOnce(TYPE);

    assertThat(steps).containsExactly("open", "handle", "commit", "open", "commit");
    verify(store).fail(any(), any(), eq(IllegalStateException.class.getName()));
  }

  /**
   * Depois da falha no {@code COMMIT}, o Spring só pede o {@code ROLLBACK} quando traduz o estado
   * do erro. O que importa é se alguém abre outra transação.
   */
  private List<String> stepsWithoutRollback() {
    return steps.stream().filter(step -> !step.equals("rollback")).toList();
  }

  private void assertLeftAlone() {
    verify(store, never()).fail(any(), any(), any());
    verify(store, never()).reschedule(any(), any(), any());
    assertThat(log.list)
        .singleElement()
        .satisfies(event -> {
          assertThat(event.getLevel()).isEqualTo(Level.WARN);
          assertThat(event.getFormattedMessage())
              .startsWith("job " + id + " of type " + TYPE + " has an unknown commit result: ")
              .matches(".*: [A-Za-z.]+")
              .doesNotContain(canary);
          assertThat(event.getThrowableProxy()).isNull();
        });
  }

  private static Logger logger() {
    return (Logger) LoggerFactory.getLogger(JobRunner.class);
  }

  private JobRunner runner(TypedJobHandler handler) {
    return new JobRunner(
        store,
        new RealTransactions(),
        List.of(handler),
        Clock.systemUTC(),
        new Backoff(Duration.ofSeconds(1), Duration.ofSeconds(2), 0.0, () -> 0.0),
        1,
        Duration.ofMinutes(1));
  }

  private final class SingleHandler implements JobHandler {
    private @Nullable RuntimeException failure;
    private @Nullable RuntimeException failureAfterCommit;

    @Override
    public String type() {
      return TYPE;
    }

    @Override
    public void handle(Job job) {
      steps.add("handle");
      if (failure != null) {
        throw failure;
      }
      RuntimeException late = failureAfterCommit;
      if (late != null) {
        TransactionSynchronizationManager.registerSynchronization(
            new TransactionSynchronization() {
              @Override
              public void afterCommit() {
                throw late;
              }
            });
      }
    }
  }

  private final class ThreePhases implements PhasedJobHandler<String, String> {
    @Override
    public String type() {
      return TYPE;
    }

    @Override
    public EphemeralValue<String> prepare(Job job) {
      steps.add("prepare");
      return EphemeralValue.of("value");
    }

    @Override
    public String call(Job job, EphemeralValue<String> value) {
      steps.add("call");
      return "accepted";
    }

    @Override
    public void apply(Job job, EphemeralValue<String> value, String result) {
      steps.add("apply");
    }

    @Override
    public Duration callDeadline() {
      return Duration.ofSeconds(1);
    }

    @Override
    public Duration applyDeadline() {
      return Duration.ofSeconds(1);
    }
  }

  /** Contexto de tenant sem banco, com a transação do Spring sobre a conexão falsa. */
  private final class RealTransactions implements TenantContext {
    private final JdbcTransactionManager manager = new JdbcTransactionManager(new Connections());

    @Override
    public <T extends @Nullable Object> T call(TenantScope scope, TransactionCallback<T> work) {
      return new TransactionTemplate(manager).execute(work);
    }

    @Override
    public <T extends @Nullable Object> T call(
        TenantScope scope, TransactionDefinition transaction, TransactionCallback<T> work) {
      return new TransactionTemplate(manager, transaction).execute(work);
    }

    @Override
    public TenantScope currentScope() {
      throw new UnsupportedOperationException("not used by the job runner");
    }

    @Override
    public <T extends @Nullable Object> T switchScope(TenantScope scope, Supplier<T> work) {
      throw new UnsupportedOperationException("the scope switch is only for the ops tool");
    }
  }

  private final class Connections extends AbstractDataSource {
    @Override
    public Connection getConnection() {
      steps.add("open");
      return (Connection)
          Proxy.newProxyInstance(
              getClass().getClassLoader(),
              new Class<?>[] {Connection.class},
              (proxy, method, args) -> {
                switch (method.getName()) {
                  case "commit" -> {
                    steps.add("commit");
                    SQLException failure = commitFailure;
                    if (failure != null && commitsBefore-- == 0) {
                      commitFailure = null;
                      throw failure;
                    }
                  }
                  case "rollback" -> steps.add("rollback");
                  default -> {}
                }
                Class<?> type = method.getReturnType();
                if (type == boolean.class) {
                  return method.getName().equals("getAutoCommit");
                }
                return type == int.class ? (Object) 0 : null;
              });
    }

    @Override
    public Connection getConnection(String username, String password) {
      return getConnection();
    }
  }
}
