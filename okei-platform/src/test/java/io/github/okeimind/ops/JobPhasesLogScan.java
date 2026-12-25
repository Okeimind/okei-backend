package io.github.okeimind.ops;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.github.okeimind.ops.internal.jobs.Backoff;
import io.github.okeimind.ops.internal.jobs.JobRunner;
import io.github.okeimind.ops.internal.jobs.JobStore;
import io.github.okeimind.ops.internal.jobs.JobStore.ClaimedJob;
import io.github.okeimind.ops.internal.jobs.JobStore.StoredJob;
import io.github.okeimind.tenancy.TenantContext;
import io.github.okeimind.tenancy.TenantScope;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Caminhos do modo de três fases para a varredura de log, no {@link JobRunner} real com a fila
 * simulada: sucesso, falha de cada fase com o valor na mensagem da exceção, lease que não confere,
 * repetição e falha que sobe do {@code COMMIT}, de um {@code afterCommit} registrado pelo tratador
 * na primeira ou na terceira fase, com o valor também nas causas. O valor da primeira fase é um
 * canário sem dígitos, gerado por código a cada execução do tratador. Guarda também o texto de toda
 * exceção que atravessa a transação e do {@link Error} que chega ao agendador.
 */
final class JobPhasesLogScan {

  private static final String TYPE = "test.phases-log-scan";
  private static final Logger CALLER =
      LoggerFactory.getLogger("io.github.okeimind.notifications.caller");
  private static final Clock CLOCK =
      Clock.fixed(Instant.parse("2026-12-12T10:00:00.123456Z"), ZoneOffset.UTC);

  final List<String> lines = new ArrayList<>();
  final List<String> controlLines = new ArrayList<>();
  final List<String> exceptionTexts = new ArrayList<>();
  final List<String> canaries = new ArrayList<>();
  final List<Object> valueTexts = new ArrayList<>();
  final List<String> recordedErrors = new ArrayList<>();
  final List<String> escapedErrors = new ArrayList<>();
  int applied;

  private final JobStore store = mock(JobStore.class);
  private String failingPhase = "";

  /** Estado gravado do job da execução corrente. */
  private String jobStatus = "running";

  static JobPhasesLogScan run() {
    JobPhasesLogScan scan = new JobPhasesLogScan();
    try (CapturedLogs captured = CapturedLogs.start()) {
      scan.exercise();
      scan.lines.addAll(captured.lines());
    }
    // Controle: o canário escrito de propósito aparece na captura.
    try (CapturedLogs captured = CapturedLogs.start()) {
      CALLER.warn("control value " + scan.canaries.getFirst());
      scan.controlLines.addAll(captured.lines());
    }
    return scan;
  }

  private void exercise() {
    when(store.reschedule(any(), any(), any()))
        .thenAnswer(invocation -> {
          recordedErrors.add(invocation.getArgument(2));
          return !failingPhase.startsWith("commit of apply");
        });
    execute(1, true, "");
    execute(1, true, "prepare");
    execute(1, true, "call");
    execute(2, true, "");
    execute(1, true, "apply");
    execute(1, false, "");
    execute(1, true, "commit of prepare");
    execute(1, true, "commit of apply");
    for (String phase : List.of("commit of prepare", "commit of apply")) {
      try {
        execute(1, true, phase + " with an error");
      } catch (Error e) {
        escapedErrors.add(KeyMaterialLogScan.textOf(e));
      }
    }
  }

  private void execute(int attempt, boolean leaseHolds, String phaseThatFails) {
    failingPhase = phaseThatFails;
    UUID id = UUID.randomUUID();
    ClaimedJob claimed =
        new ClaimedJob(
            id,
            TYPE,
            UUID.randomUUID(),
            UUID.randomUUID(),
            "production",
            attempt,
            UUID.randomUUID());
    when(store.claim(eq(TYPE), anyInt(), any())).thenReturn(List.of(claimed));
    when(store.find(id))
        .thenAnswer(invocation ->
            Optional.of(new StoredJob(TYPE, JobPayload.empty(), jobStatus, attempt, 8)));
    when(store.complete(any(), any()))
        .thenAnswer(invocation -> {
          jobStatus = phaseThatFails.startsWith("commit of apply") ? "done" : "running";
          return leaseHolds;
        });
    // Depois do when: refazer a simulação de complete chama a resposta anterior.
    jobStatus = "running";
    new JobRunner(
            store,
            new CrossedExceptions(),
            List.of(new CanaryHandler()),
            CLOCK,
            new Backoff(Duration.ofSeconds(1), Duration.ofSeconds(2), 0.0, () -> 0.0),
            1,
            Duration.ofMinutes(1))
        .runOnce(TYPE);
  }

  private final class CanaryHandler implements PhasedJobHandler<String, String> {

    @Override
    public String type() {
      return TYPE;
    }

    @Override
    public EphemeralValue<String> prepare(Job job) {
      String canary = "canary" + ObjectKeyLogScan.lettersOnly(new SecureRandom().generateSeed(12));
      canaries.add(canary);
      failWith("prepare", canary);
      failAfterCommit("commit of prepare", canary);
      return EphemeralValue.of(canary);
    }

    @Override
    public String call(Job job, EphemeralValue<String> value) {
      valueTexts.add(value.toString());
      failWith("call", value.get());
      return "accepted";
    }

    @Override
    public void apply(Job job, EphemeralValue<String> value, String result) {
      failWith("apply", value.get());
      failAfterCommit("commit of apply", value.get());
      applied++;
    }

    private void failWith(String phase, String value) {
      if (phase.equals(failingPhase)) {
        throw new IllegalStateException("could not finish " + phase + " with " + value);
      }
    }

    private void failAfterCommit(String phase, String value) {
      if (!failingPhase.startsWith(phase)) {
        return;
      }
      String message = "could not finish after commit with " + value;
      Throwable cause =
          new IllegalArgumentException(message, new UnsupportedOperationException(message));
      boolean error = failingPhase.endsWith("with an error");
      TransactionSynchronizationManager.registerSynchronization(
          new TransactionSynchronization() {
            @Override
            public void afterCommit() {
              if (error) {
                throw new AssertionError(message, cause);
              }
              throw new IllegalStateException(message, cause);
            }
          });
    }

    @Override
    public Duration callDeadline() {
      return Duration.ofSeconds(10);
    }

    @Override
    public Duration applyDeadline() {
      return Duration.ofSeconds(5);
    }
  }

  /**
   * Contexto sem banco, com o ciclo de transação do Spring, que registra a exceção que atravessa a
   * transação, como o Spring faz quando o rollback falha.
   */
  private final class CrossedExceptions implements TenantContext {

    @Override
    public <T extends @Nullable Object> T call(TenantScope scope, TransactionCallback<T> work) {
      return call(scope, TransactionDefinition.withDefaults(), work);
    }

    @Override
    public <T extends @Nullable Object> T call(
        TenantScope scope, TransactionDefinition transaction, TransactionCallback<T> work) {
      return new TransactionTemplate(new NoDatabase(), transaction)
          .execute(status -> {
            try {
              return work.doInTransaction(status);
            } catch (RuntimeException e) {
              exceptionTexts.add(KeyMaterialLogScan.textOf(e));
              CALLER.error("rollback failed: " + e, e);
              throw e;
            }
          });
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

  /** Gerenciador do Spring sem recurso: só o ciclo da transação e das sincronizações. */
  private static final class NoDatabase extends AbstractPlatformTransactionManager {

    private static final long serialVersionUID = 1L;

    @Override
    protected Object doGetTransaction() {
      return new Object();
    }

    @Override
    protected void doBegin(Object transaction, TransactionDefinition definition) {}

    @Override
    protected void doCommit(DefaultTransactionStatus status) {}

    @Override
    protected void doRollback(DefaultTransactionStatus status) {}
  }
}
