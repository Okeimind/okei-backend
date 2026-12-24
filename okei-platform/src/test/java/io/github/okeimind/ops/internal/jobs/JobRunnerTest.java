package io.github.okeimind.ops.internal.jobs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.github.okeimind.audit.ActorContext;
import io.github.okeimind.audit.AuditActor;
import io.github.okeimind.ops.Job;
import io.github.okeimind.ops.JobHandler;
import io.github.okeimind.ops.JobPayload;
import io.github.okeimind.ops.PermanentJobFailureException;
import io.github.okeimind.ops.internal.jobs.JobStore.ClaimedJob;
import io.github.okeimind.ops.internal.jobs.JobStore.StoredJob;
import io.github.okeimind.tenancy.TenantContext;
import io.github.okeimind.tenancy.TenantScope;
import java.lang.reflect.Method;
import java.time.Clock;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionCallback;

class JobRunnerTest {

  @Test
  void registersOneHandlerPerType() {
    JobRunner runner = runner(handler("notifications.send"), handler("sealing.seal"));

    assertThat(runner.types()).containsExactlyInAnyOrder("notifications.send", "sealing.seal");
  }

  @Test
  void refusesTwoHandlersForTheSameType() {
    assertThatThrownBy(() -> runner(handler("notifications.send"), handler("notifications.send")))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("notifications.send");
  }

  @Test
  void refusesAHandlerWithAnInvalidType() {
    assertThatThrownBy(() -> runner(handler("Notifications Send")))
        .isInstanceOf(IllegalStateException.class);
  }

  @Test
  void refusesToRunATypeWithoutHandler() {
    JobRunner runner = runner(handler("notifications.send"));

    assertThatThrownBy(() -> runner.runOnce("sealing.seal"))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void permanentFailureFailsTheJobAtOnceWithTheClassOfTheCause() {
    JobStore store = storeWithOneRunningJob("anchors.stamp", 1, 3);
    JobRunner runner =
        runner(
            store,
            failing(
                "anchors.stamp",
                new PermanentJobFailureException(new IllegalStateException("tsa body"))));

    runner.runOnce("anchors.stamp");

    verify(store)
        .fail(argThat(JobRunnerTest::isTheJob), any(), eq(IllegalStateException.class.getName()));
    verify(store, never()).reschedule(any(), any(), any());
  }

  @Test
  void ordinaryFailureIsRescheduledWhileAttemptsRemain() {
    JobStore store = storeWithOneRunningJob("anchors.stamp", 1, 3);
    JobRunner runner = runner(store, failing("anchors.stamp", new IllegalStateException("x")));

    runner.runOnce("anchors.stamp");

    verify(store)
        .reschedule(
            argThat(JobRunnerTest::isTheJob), any(), eq(IllegalStateException.class.getName()));
    verify(store, never()).fail(any(), any(), any());
  }

  /** O runner não declara ator de trilha: o tratador roda sem ator e declara o dele. */
  @Test
  void handlerRunsWithoutADeclaredAuditActor() {
    JobStore store = storeWithOneRunningJob("anchors.stamp", 1, 3);
    List<Optional<AuditActor>> seen = new java.util.ArrayList<>();
    JobRunner runner =
        runner(
            store,
            new JobHandler() {
              @Override
              public String type() {
                return "anchors.stamp";
              }

              @Override
              public void handle(Job job) {
                seen.add(ActorContext.current());
              }
            });

    ActorContext.run(AuditActor.operator(UUID.randomUUID()), () -> {});
    runner.runOnce("anchors.stamp");

    assertThat(seen).containsExactly(Optional.empty());
  }

  private static final UUID JOB = UUID.randomUUID();
  private static final UUID TOKEN = UUID.randomUUID();

  /** O job reivindicado, com o token de lease da reivindicação. */
  private static boolean isTheJob(ClaimedJob job) {
    return job.id().equals(JOB) && job.attempt() == 1 && job.leaseToken().equals(TOKEN);
  }

  private static JobStore storeWithOneRunningJob(String type, int attempt, int maxAttempts) {
    JobStore store = mock(JobStore.class);
    when(store.claim(eq(type), anyInt(), any()))
        .thenReturn(
            List.of(
                new ClaimedJob(
                    JOB,
                    type,
                    UUID.randomUUID(),
                    UUID.randomUUID(),
                    "production",
                    attempt,
                    TOKEN)));
    when(store.find(JOB))
        .thenReturn(
            Optional.of(new StoredJob(type, JobPayload.empty(), "running", attempt, maxAttempts)));
    when(store.complete(any(), any())).thenReturn(true);
    return store;
  }

  private static JobRunner runner(JobStore store, JobHandler handler) {
    return new JobRunner(
        store,
        new InlineTenantContext(),
        List.of(handler),
        Clock.systemUTC(),
        new Backoff(Duration.ofSeconds(1), Duration.ofSeconds(2), 0.0, () -> 0.0),
        10,
        Duration.ofMinutes(1));
  }

  private static JobHandler failing(String type, RuntimeException failure) {
    return new JobHandler() {
      @Override
      public String type() {
        return type;
      }

      @Override
      public void handle(Job job) {
        throw failure;
      }
    };
  }

  /** Contexto de tenant sem banco: roda o trabalho na hora, numa transação simulada. */
  private static final class InlineTenantContext implements TenantContext {
    @Override
    public <T> T call(TenantScope scope, TransactionCallback<T> work) {
      return work.doInTransaction(new SimpleTransactionStatus());
    }

    @Override
    public <T> T call(
        TenantScope scope, TransactionDefinition transaction, TransactionCallback<T> work) {
      return work.doInTransaction(new SimpleTransactionStatus());
    }

    @Override
    public TenantScope currentScope() {
      throw new UnsupportedOperationException("not used by the job runner");
    }

    @Override
    public <T extends @Nullable Object> T switchScope(
        TenantScope scope, java.util.function.Supplier<T> work) {
      throw new UnsupportedOperationException("the scope switch is only for the ops tool");
    }
  }

  @Test
  void jobStoreDoesNotOpenTheTenantContext() {
    assertThat(Arrays.stream(JobStore.class.getDeclaredMethods()).map(Method::getName))
        .doesNotContain("openAccountContext");
  }

  private static JobRunner runner(JobHandler... handlers) {
    return new JobRunner(
        mock(JobStore.class),
        mock(TenantContext.class),
        List.of(handlers),
        Clock.systemUTC(),
        new Backoff(Duration.ofSeconds(1), Duration.ofSeconds(2), 0.0, () -> 0.0),
        10,
        Duration.ofMinutes(1));
  }

  private static JobHandler handler(String type) {
    return new JobHandler() {
      @Override
      public String type() {
        return type;
      }

      @Override
      public void handle(Job job) {}
    };
  }
}
