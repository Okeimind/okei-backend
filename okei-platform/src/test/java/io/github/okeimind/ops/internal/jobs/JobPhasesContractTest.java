package io.github.okeimind.ops.internal.jobs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.github.okeimind.ops.EphemeralValue;
import io.github.okeimind.ops.Job;
import io.github.okeimind.ops.JobHandler;
import io.github.okeimind.ops.JobPayload;
import io.github.okeimind.ops.PermanentJobFailureException;
import io.github.okeimind.ops.PhasedJobHandler;
import io.github.okeimind.ops.TypedJobHandler;
import io.github.okeimind.ops.internal.jobs.JobStore.ClaimedJob;
import io.github.okeimind.ops.internal.jobs.JobStore.StoredJob;
import io.github.okeimind.shared.UuidV7Generator;
import io.github.okeimind.tenancy.TenantContext;
import io.github.okeimind.tenancy.TenantScope;
import java.io.PrintWriter;
import java.io.Serializable;
import java.io.StringWriter;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import javax.sql.DataSource;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Contrato do modo de três fases, com a fila e a transação simuladas: a ordem das fases, o que cada
 * falha interrompe, a conta do lease na subida, a reivindicação de um job por vez e o papel em que
 * o modo existe.
 */
class JobPhasesContractTest {

  private static final String TYPE = "test.phased";
  private static final Clock CLOCK =
      Clock.fixed(Instant.parse("2026-03-02T12:00:00.500Z"), ZoneOffset.UTC);
  private static final Duration LEASE = Duration.ofMinutes(1);

  private final List<String> steps = new ArrayList<>();
  private final AtomicLong nanos = new AtomicLong(System.nanoTime());
  private final JobStore store = mock(JobStore.class);
  private final RecordingTenantContext tenants = new RecordingTenantContext(steps);

  // Ordem das fases

  @Test
  void callRunsBetweenTwoTransactionsAndTheJobIsCompletedInTheSecond() {
    claimOnce(1);
    when(store.complete(any(), any()))
        .thenAnswer(invocation -> {
          steps.add("complete");
          return true;
        });

    assertThat(runner(new StepHandler()).runOnce(TYPE)).isEqualTo(1);

    assertThat(steps)
        .containsExactly(
            "begin", "prepare", "commit", "call", "begin", "complete", "apply", "commit");
  }

  @Test
  void handlerSeesTheAttemptAndTheSameValueInEveryPhaseAndTheValueIsDiscardedAtTheEnd() {
    claimOnce(2);
    when(store.complete(any(), any())).thenReturn(true);
    StepHandler handler = new StepHandler();

    runner(handler).runOnce(TYPE);

    assertThat(handler.attempts).containsExactly(2, 2, 2);
    assertThat(handler.seen).hasSize(3);
    assertThat(handler.seen).allMatch(value -> value == handler.seen.getFirst());
    assertDiscarded(handler);
  }

  @Test
  void failureOfTheFirstPhaseSkipsTheCallAndIsRescheduled() {
    claimOnce(1);
    StepHandler handler = new StepHandler();
    handler.prepareFailure = new IllegalStateException("x");

    runner(handler).runOnce(TYPE);

    assertThat(steps).startsWith("begin", "prepare", "rollback").doesNotContain("call", "apply");
    verify(store).reschedule(any(), any(), eq(IllegalStateException.class.getName()));
    verify(store, never()).complete(any(), any());
  }

  @Test
  void failureOfTheCallSkipsTheLastPhaseAndDiscardsTheValue() {
    claimOnce(1);
    StepHandler handler = new StepHandler();
    handler.callFailure = new java.io.IOException("x");

    runner(handler).runOnce(TYPE);

    assertThat(steps).startsWith("begin", "prepare", "commit", "call").doesNotContain("apply");
    verify(store).reschedule(any(), any(), eq(java.io.IOException.class.getName()));
    verify(store, never()).complete(any(), any());
    assertDiscarded(handler);
  }

  @Test
  void permanentFailureOfTheCallFailsTheJobWithTheClassOfTheCause() {
    claimOnce(1);
    StepHandler handler = new StepHandler();
    handler.callFailure = new PermanentJobFailureException(new java.io.IOException("x"));

    runner(handler).runOnce(TYPE);

    assertThat(steps).doesNotContain("apply");
    verify(store).fail(any(), any(), eq(java.io.IOException.class.getName()));
    verify(store, never()).reschedule(any(), any(), any());
  }

  @Test
  void callThatReturnsNullIsATechnicalFailureAndNeverAResult() {
    claimOnce(1);
    StepHandler handler = new StepHandler();
    handler.result = null;

    runner(handler).runOnce(TYPE);

    assertThat(steps).contains("call").doesNotContain("apply");
    verify(store).reschedule(any(), any(), eq(NullPointerException.class.getName()));
  }

  /**
   * A falha definitiva que sobe do {@code COMMIT} da primeira fase vale como a do tratador: o job
   * termina, com a classe da causa.
   */
  @Test
  void permanentFailureFromTheFirstCommitFailsTheJobAtOnce() {
    claimOnce(1);
    tenants.commitFailure = new PermanentJobFailureException(new java.io.IOException("x"));

    runner(new StepHandler()).runOnce(TYPE);

    assertThat(steps).doesNotContain("call", "apply");
    verify(store).fail(any(), any(), eq(java.io.IOException.class.getName()));
    verify(store, never()).reschedule(any(), any(), any());
  }

  // O log depois do COMMIT que conclui o job

  /** O job já está em {@code done}: o log não diz que ele falhou nem que guarda o lease. */
  @ParameterizedTest
  @ValueSource(strings = {"exception", "permanent failure", "error"})
  void failureAfterTheLastCommitIsLoggedAsAJobThatIsDone(String kind) {
    String canary = "canary-" + UUID.randomUUID();
    claimOnce(1);
    completes();
    Throwable failure =
        switch (kind) {
          case "exception" -> new IllegalStateException(canary);
          case "permanent failure" ->
              new PermanentJobFailureException(new IllegalStateException(canary));
          default -> new AssertionError(canary);
        };
    tenants.commitFailure = failure;
    tenants.commitsBeforeTheFailure = 1;

    List<String> logged =
        loggedBy(() -> {
          Throwable thrown = catchThrowable(() -> runner(new StepHandler()).runOnce(TYPE));
          assertThat(thrown != null).isEqualTo(kind.equals("error"));
        });

    String recorded =
        kind.equals("error")
            ? AssertionError.class.getName()
            : IllegalStateException.class.getName();
    List<String> expected = new ArrayList<>();
    if (kind.equals("error")) {
      expected.add("ERROR " + THE_JOB + " ended with " + recorded);
    }
    expected.add(
        "ERROR " + THE_JOB + " is done, and something failed after its commit: " + recorded);
    assertThat(logged).containsExactlyElementsOf(expected);
    assertThat(String.join("", logged)).doesNotContain(canary);
  }

  /**
   * A linha com a classe do {@code Error} sai antes da transação que lê o estado: com o banco sem
   * responder, ela já está no log.
   */
  @Test
  void errorIsLoggedBeforeTheDatabaseIsAskedForTheState() {
    claimOnce(1);
    StepHandler handler = new StepHandler();
    handler.callFailure = new AssertionError("x");
    tenants.onBegin = () -> LoggerFactory.getLogger(JobRunner.class).info("transaction");

    List<String> logged = loggedBy(() -> catchThrowable(() -> runner(handler).runOnce(TYPE)));

    assertThat(logged)
        .containsExactly(
            "INFO transaction",
            "ERROR " + THE_JOB + " ended with java.lang.AssertionError",
            "INFO transaction",
            "WARN " + THE_JOB + " keeps its lease");
  }

  /** O {@code Error} da primeira fase deixa o job em execução, com o lease. */
  @Test
  void errorAfterTheFirstCommitIsLoggedAsAJobThatKeepsItsLease() {
    claimOnce(1);
    tenants.commitFailure = new AssertionError("x");

    List<String> logged =
        loggedBy(() -> catchThrowable(() -> runner(new StepHandler()).runOnce(TYPE)));

    assertThat(logged)
        .containsExactly(
            "ERROR " + THE_JOB + " ended with java.lang.AssertionError",
            "WARN " + THE_JOB + " keeps its lease");
  }

  /** Outra reivindicação já tem o job, em execução ou concluído: esta não diz que o guarda. */
  @ParameterizedTest
  @CsvSource({"exception, running", "exception, done", "error, running", "error, done"})
  void failureOfAJobThatBelongsToAnotherClaimIsNotLoggedAsRecorded(String kind, String status) {
    claimOnce(1);
    StepHandler handler = new StepHandler();
    boolean error = kind.equals("error");
    handler.callFailure = error ? new AssertionError("x") : new IllegalStateException("x");
    when(store.find(JOB))
        .thenReturn(Optional.of(stored("running", 1)))
        .thenReturn(Optional.of(stored("running", 1)))
        .thenReturn(Optional.of(stored(status, 2)));

    List<String> logged = loggedBy(() -> catchThrowable(() -> runner(handler).runOnce(TYPE)));

    String name = handler.callFailure.getClass().getName();
    List<String> expected = new ArrayList<>();
    if (error) {
      expected.add("ERROR " + THE_JOB + " ended with " + name);
    }
    expected.add("WARN " + THE_JOB + " lost its lease before its failure was recorded: " + name);
    assertThat(logged).containsExactlyElementsOf(expected);
  }

  /** A leitura do estado que falha, também com {@code Error}, não troca o que sai do laço. */
  @ParameterizedTest
  @ValueSource(classes = {IllegalStateException.class, StackOverflowError.class})
  void errorStillLeavesTheLoopWhenTheStateCannotBeRead(Class<? extends Throwable> reading)
      throws Exception {
    claimOnce(1);
    StepHandler handler = new StepHandler();
    handler.callFailure = new AssertionError("x");
    when(store.find(JOB))
        .thenReturn(Optional.of(stored("running", 1)))
        .thenReturn(Optional.of(stored("running", 1)))
        .thenThrow(reading.getConstructor(String.class).newInstance("canary"));

    List<String> logged =
        loggedBy(() ->
            assertThatThrownBy(() -> runner(handler).runOnce(TYPE))
                .isInstanceOf(Error.class)
                .hasMessage("job phase ended with java.lang.AssertionError"));

    assertThat(logged)
        .containsExactly(
            "ERROR " + THE_JOB + " ended with java.lang.AssertionError",
            "WARN "
                + THE_JOB
                + " may still hold its lease, its state could not be read: "
                + reading.getName());
  }

  /** Sem o valor, a primeira fase é desfeita: nada vai ao COMMIT e a chamada não acontece. */
  @Test
  void firstPhaseThatReturnsNullIsATechnicalFailureAndNeverReachesTheCall() {
    claimOnce(1);
    StepHandler handler =
        new StepHandler() {
          @Override
          public EphemeralValue<String> prepare(Job job) {
            steps.add("prepare");
            return null;
          }
        };

    runner(handler).runOnce(TYPE);

    assertThat(steps).startsWith("begin", "prepare", "rollback").doesNotContain("call", "apply");
    verify(store).reschedule(any(), any(), eq(NullPointerException.class.getName()));
  }

  @Test
  void lostLeaseInTheLastPhaseNeverReachesTheHandlerAndIsNotAFailure() {
    claimOnce(1);
    when(store.complete(any(), any())).thenReturn(false);
    StepHandler handler = new StepHandler();

    runner(handler).runOnce(TYPE);

    assertThat(steps)
        .containsExactly("begin", "prepare", "commit", "call", "begin", "rollback")
        .doesNotContain("apply");
    verify(store, never()).reschedule(any(), any(), any());
    verify(store, never()).fail(any(), any(), any());
    assertDiscarded(handler);
  }

  @Test
  void transactionsRunWithTheDeadlinesOfTheHandlerRoundedUpToTheSecond() {
    claimOnce(1);
    when(store.complete(any(), any())).thenReturn(true);
    StepHandler handler = new StepHandler();
    handler.prepare = Duration.ofMillis(2001);
    handler.apply = Duration.ofMillis(1500);

    runner(handler).runOnce(TYPE);

    assertThat(tenants.timeouts).containsExactly(3, 2);
  }

  /**
   * O gerenciador de transação registra a exceção que atravessa a transação quando o rollback
   * falha. O que atravessa não leva a mensagem do tratador nem na causa.
   */
  @Test
  void exceptionThatCrossesTheTransactionCarriesNothingOfTheHandler() {
    String canary = "canary-" + UUID.randomUUID();
    StepHandler first = new StepHandler();
    first.prepareFailure = new IllegalStateException("value " + canary);
    claimOnce(1);
    runner(first).runOnce(TYPE);

    StepHandler last = new StepHandler();
    last.applyFailure = new IllegalStateException("value " + canary);
    claimOnce(1);
    when(store.complete(any(), any())).thenReturn(true);
    runner(last).runOnce(TYPE);

    assertThat(tenants.crossed).hasSize(2);
    for (Throwable crossed : tenants.crossed) {
      assertThat(textOf(crossed)).isNotBlank().doesNotContain(canary);
    }
  }

  /**
   * O {@link Error} de uma fase sai do laço sem a mensagem do tratador, e o que atravessa a
   * transação também não a leva. O job não é reagendado: fica com o lease, como numa queda.
   */
  @ParameterizedTest
  @ValueSource(strings = {"prepare", "call", "apply"})
  void errorOfAPhaseLeavesTheLoopWithoutTheMessageOfTheHandler(String phase) {
    String canary = "canary-" + UUID.randomUUID();
    claimOnce(1);
    when(store.complete(any(), any())).thenReturn(true);
    StepHandler handler = new StepHandler();
    Throwable failure = new AssertionError("value " + canary, new IllegalStateException(canary));
    switch (phase) {
      case "prepare" -> handler.prepareFailure = failure;
      case "call" -> handler.callFailure = failure;
      default -> handler.applyFailure = failure;
    }

    Throwable thrown = catchThrowable(() -> runner(handler).runOnce(TYPE));

    assertThat(thrown)
        .isInstanceOf(Error.class)
        .hasMessageContaining(AssertionError.class.getName())
        .hasNoCause();
    assertThat(thrown.getStackTrace()).isEqualTo(failure.getStackTrace());
    assertThat(tenants.crossed).hasSize(phase.equals("call") ? 0 : 1);
    List<Throwable> visible = new ArrayList<>(tenants.crossed);
    visible.add(thrown);
    assertThat(visible).allSatisfy(error -> assertThat(textOf(error)).doesNotContain(canary));
    verify(store, never()).reschedule(any(), any(), any());
    verify(store, never()).fail(any(), any(), any());
    if (!phase.equals("prepare")) {
      assertDiscarded(handler);
    }
  }

  // Valor em memória

  /** O lease perdido e o COMMIT que falha deixam a primeira fase depois de o valor nascer. */
  @Test
  void valueIsDiscardedWhenTheFirstPhaseFailsAfterTheHandler() {
    StepHandler lost = new StepHandler();
    claimOnce(1);
    when(store.find(JOB))
        .thenReturn(Optional.of(new StoredJob(TYPE, JobPayload.empty(), "running", 1, 8)))
        .thenReturn(Optional.of(new StoredJob(TYPE, JobPayload.empty(), "running", 2, 8)));
    runner(lost).runOnce(TYPE);

    StepHandler uncommitted = new StepHandler();
    claimOnce(1);
    tenants.commitFailure = new TransactionSystemException("commit failed");
    runner(uncommitted).runOnce(TYPE);

    assertThat(steps).contains("prepare").doesNotContain("call");
    assertDiscarded(lost);
    assertDiscarded(uncommitted);
  }

  @Test
  void ephemeralValueHidesItsContentAndCannotBeSerialized() {
    String secret = UUID.randomUUID().toString();
    EphemeralValue<String> value = EphemeralValue.of(secret);

    assertThat(value.get()).isEqualTo(secret);
    assertThat(value.toString()).isEqualTo("EphemeralValue[hidden]");
    assertThat(value).isNotInstanceOf(Serializable.class);

    value.discard();
    assertThatThrownBy(value::get)
        .isInstanceOf(IllegalStateException.class)
        .hasMessageNotContaining(secret);
  }

  // Lease e reivindicação

  @Test
  void leaseMustBeLongerThanTheThreeDeadlinesTogether() {
    StepHandler handler = new StepHandler();
    handler.call = Duration.ofSeconds(20);
    handler.apply = Duration.ofSeconds(10);

    assertThatThrownBy(() -> runner(handler, Duration.ofSeconds(35)))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("okei.jobs.lease")
        .hasMessageContaining(TYPE);
    assertThatCode(() -> runner(handler, Duration.ofSeconds(36))).doesNotThrowAnyException();
  }

  /** A fração do prazo de uma transação sobe para o segundo, e a conta usa o prazo real. */
  @Test
  void leaseCountsTheTransactionDeadlinesRoundedUp() {
    StepHandler roundedApply = new StepHandler();
    roundedApply.apply = Duration.ofMillis(9100);
    StepHandler roundedPrepare = new StepHandler();
    roundedPrepare.prepare = Duration.ofMillis(9100);

    assertThatThrownBy(() -> runner(roundedApply, Duration.ofSeconds(25)))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() -> runner(roundedPrepare, Duration.ofSeconds(25)))
        .isInstanceOf(IllegalStateException.class);
  }

  /**
   * O lease já passou quando a primeira fase termina, e nenhum outro worker pegou o job ainda. A
   * chamada não acontece, e o job fica para quem o reivindicar.
   */
  @Test
  void callDoesNotStartAfterTheLeaseHasRunOut() {
    StepHandler handler = slowPrepare(LEASE);
    claimOnce(1);

    runner(handler).runOnce(TYPE);

    assertThat(steps).containsExactly("begin", "prepare", "commit");
    verify(store, never()).complete(any(), any());
    verify(store, never()).reschedule(any(), any(), any());
    assertDiscarded(handler);
  }

  @Test
  void callStartsWhileTheLeaseHolds() {
    claimOnce(1);
    when(store.complete(any(), any())).thenReturn(true);

    runner(slowPrepare(LEASE.minusNanos(1))).runOnce(TYPE);

    assertThat(steps).contains("call", "apply");
  }

  private StepHandler slowPrepare(Duration elapsed) {
    return new StepHandler() {
      @Override
      public EphemeralValue<String> prepare(Job job) throws Exception {
        nanos.addAndGet(elapsed.toNanos());
        return super.prepare(job);
      }
    };
  }

  @Test
  void deadlinesMustBePositive() {
    StepHandler withoutCall = new StepHandler();
    withoutCall.call = Duration.ZERO;
    StepHandler withoutApply = new StepHandler();
    withoutApply.apply = Duration.ZERO;
    StepHandler withoutPrepare = new StepHandler();
    withoutPrepare.prepare = Duration.ZERO;

    assertThatThrownBy(() -> runner(withoutCall)).isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() -> runner(withoutApply)).isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() -> runner(withoutPrepare)).isInstanceOf(IllegalStateException.class);
  }

  /** O lease de um job não corre durante a chamada externa do job anterior do mesmo lote. */
  @Test
  void jobsAreClaimedOneAtATimeEachAfterThePreviousOneEnded() {
    when(store.claim(eq(TYPE), anyInt(), any()))
        .thenAnswer(invocation -> {
          steps.add("claim " + invocation.getArgument(1));
          return steps.stream().filter("claim 1"::equals).count() <= 2
              ? List.of(claimed(1))
              : List.of();
        });
    stored(1);
    when(store.complete(any(), any())).thenReturn(true);

    assertThat(runner(new StepHandler()).runOnce(TYPE)).isEqualTo(2);

    assertThat(steps)
        .filteredOn(step -> step.startsWith("claim") || step.equals("call"))
        .containsExactly("claim 1", "call", "claim 1", "call", "claim 1");
  }

  /** O lease pedido ao banco é o mesmo que a subida comparou com os prazos. */
  @Test
  void jobIsClaimedWithTheWholeLeaseComparedWithTheDeadlines() {
    claimOnce(1);

    runner(new StepHandler()).runOnce(TYPE);

    verify(store, times(2)).claim(TYPE, 1, LEASE);
  }

  @Test
  void runOnceStopsAtTheBatchSize() {
    when(store.claim(eq(TYPE), anyInt(), any())).thenReturn(List.of(claimed(1)));
    stored(1);
    when(store.complete(any(), any())).thenReturn(true);

    assertThat(runner(new StepHandler()).runOnce(TYPE)).isEqualTo(3);
    verify(store, times(3)).claim(eq(TYPE), eq(1), any());
  }

  /** Dentro de uma transação aberta, a primeira fase não teria o próprio COMMIT. */
  @Test
  void refusesToRunInsideAnOpenTransactionBeforeClaiming() {
    JobRunner runner = runner(new StepHandler());
    TransactionSynchronizationManager.setActualTransactionActive(true);
    try {
      assertThatThrownBy(() -> runner.runOnce(TYPE)).isInstanceOf(IllegalStateException.class);
    } finally {
      TransactionSynchronizationManager.setActualTransactionActive(false);
    }
    verify(store, never()).claim(any(), anyInt(), any());
  }

  @Test
  void handlerWithBothModesIsRefused() {
    assertThatThrownBy(() -> runner(new BothModes()))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("two execution modes");
  }

  // Papel

  /** O predicado é o perfil, na configuração automática real. Lista fixa dos outros papéis. */
  @ParameterizedTest
  @ValueSource(strings = {"api", "seal", "validator", "ops"})
  void applicationOutsideTheWorkerRoleDoesNotStartWithAThreePhaseHandler(String profile) {
    application(profile, "1m")
        .run(context ->
            assertThat(context)
                .getFailure()
                .rootCause()
                .hasMessageContaining("allowed only in the worker profile"));
  }

  @Test
  void workerStartsWithAThreePhaseHandlerAndWithTheDefaultLease() {
    application("worker", "5m")
        .run(context -> assertThat(context.getBean(JobRunner.class).types()).containsExactly(TYPE));
  }

  /** A conta do lease usa a propriedade: um valor menor que a soma dos prazos impede a subida. */
  @Test
  void workerDoesNotStartWithALeaseShorterThanTheDeadlines() {
    application("worker", "15s")
        .run(context ->
            assertThat(context)
                .getFailure()
                .rootCause()
                .hasMessageContaining("okei.jobs.lease must be longer"));
  }

  private ApplicationContextRunner application(String profile, String lease) {
    return new ApplicationContextRunner()
        .withInitializer(context -> context.getEnvironment().setActiveProfiles(profile))
        .withConfiguration(AutoConfigurations.of(JobsAutoConfiguration.class))
        .withPropertyValues("okei.jobs.lease=" + lease)
        .withBean(DataSource.class, () -> mock(DataSource.class))
        .withBean(TenantContext.class, () -> mock(TenantContext.class))
        .withBean(Clock.class, () -> CLOCK)
        .withBean(UuidV7Generator.class, () -> new UuidV7Generator(CLOCK))
        .withBean(StepHandler.class, () -> new StepHandler());
  }

  // Apoio

  private void claimOnce(int attempt) {
    when(store.claim(eq(TYPE), anyInt(), any()))
        .thenReturn(List.of(claimed(attempt)))
        .thenReturn(List.of());
    stored(attempt);
  }

  /** O job passa a {@code done} na conclusão, e a fila recusa qualquer mudança depois dela. */
  private void completes() {
    when(store.complete(any(), any()))
        .thenAnswer(invocation -> {
          when(store.find(JOB)).thenReturn(Optional.of(stored("done", 1)));
          return true;
        });
  }

  private static StoredJob stored(String status, int attempt) {
    return new StoredJob(TYPE, JobPayload.empty(), status, attempt, 8);
  }

  /** O nível, a mensagem e a exceção de cada linha do {@link JobRunner}. */
  private static List<String> loggedBy(Runnable work) {
    Logger logger = (Logger) LoggerFactory.getLogger(JobRunner.class);
    ListAppender<ILoggingEvent> events = new ListAppender<>();
    events.start();
    logger.addAppender(events);
    try {
      work.run();
    } finally {
      logger.detachAppender(events);
    }
    assertThat(events.list).allMatch(event -> event.getThrowableProxy() == null);
    return events.list.stream()
        .map(event -> event.getLevel() + " " + event.getFormattedMessage())
        .toList();
  }

  private void stored(int attempt) {
    when(store.find(JOB))
        .thenReturn(Optional.of(new StoredJob(TYPE, JobPayload.empty(), "running", attempt, 8)));
  }

  private static final UUID JOB = UUID.randomUUID();

  /** Começo de toda linha do laço sobre o job. */
  private static final String THE_JOB = "job " + JOB + " of type " + TYPE;

  private static ClaimedJob claimed(int attempt) {
    return new ClaimedJob(
        JOB, TYPE, UUID.randomUUID(), UUID.randomUUID(), "production", attempt, UUID.randomUUID());
  }

  private static String textOf(Throwable error) {
    StringWriter text = new StringWriter();
    error.printStackTrace(new PrintWriter(text, true));
    return text.toString();
  }

  private static void assertDiscarded(StepHandler handler) {
    assertThatThrownBy(() -> handler.seen.getFirst().get())
        .isInstanceOf(IllegalStateException.class);
  }

  private JobRunner runner(TypedJobHandler handler) {
    return runner(handler, LEASE);
  }

  private JobRunner runner(TypedJobHandler handler, Duration lease) {
    return new JobRunner(
        store,
        tenants,
        List.of(handler),
        CLOCK,
        new Backoff(Duration.ofSeconds(1), Duration.ofSeconds(2), 0.0, () -> 0.0),
        3,
        lease,
        nanos::get);
  }

  private class StepHandler implements PhasedJobHandler<String, String> {

    private final List<Integer> attempts = new ArrayList<>();
    private final List<EphemeralValue<String>> seen = new ArrayList<>();
    private @Nullable Throwable prepareFailure;
    private @Nullable Throwable callFailure;
    private @Nullable Throwable applyFailure;
    private @Nullable String result = "accepted";
    private Duration prepare = Duration.ofSeconds(5);
    private Duration call = Duration.ofSeconds(10);
    private Duration apply = Duration.ofSeconds(5);

    @Override
    public String type() {
      return TYPE;
    }

    @Override
    public EphemeralValue<String> prepare(Job job) throws Exception {
      EphemeralValue<String> value = EphemeralValue.of("value");
      step("prepare", job, value, prepareFailure);
      return value;
    }

    @Override
    public String call(Job job, EphemeralValue<String> value) throws Exception {
      step("call", job, value, callFailure);
      return result;
    }

    @Override
    public void apply(Job job, EphemeralValue<String> value, String outcome) throws Exception {
      step("apply", job, value, applyFailure);
    }

    private void step(
        String name, Job job, EphemeralValue<String> value, @Nullable Throwable failure)
        throws Exception {
      steps.add(name);
      attempts.add(job.attempt());
      seen.add(value);
      if (failure instanceof Error error) {
        throw error;
      }
      if (failure instanceof Exception exception) {
        throw exception;
      }
    }

    @Override
    public Duration prepareDeadline() {
      return prepare;
    }

    @Override
    public Duration callDeadline() {
      return call;
    }

    @Override
    public Duration applyDeadline() {
      return apply;
    }
  }

  private static final class BothModes implements JobHandler, PhasedJobHandler<String, String> {

    @Override
    public String type() {
      return TYPE;
    }

    @Override
    public void handle(Job job) {}

    @Override
    public EphemeralValue<String> prepare(Job job) {
      return EphemeralValue.of("value");
    }

    @Override
    public String call(Job job, EphemeralValue<String> value) {
      return "accepted";
    }

    @Override
    public void apply(Job job, EphemeralValue<String> value, String result) {}

    @Override
    public Duration callDeadline() {
      return Duration.ofSeconds(1);
    }

    @Override
    public Duration applyDeadline() {
      return Duration.ofSeconds(1);
    }
  }

  /** Contexto de tenant sem banco, que anota o começo e o fim de cada transação. */
  private static final class RecordingTenantContext implements TenantContext {

    private final List<String> steps;
    private final List<Integer> timeouts = new ArrayList<>();
    private final List<Throwable> crossed = new ArrayList<>();
    private Runnable onBegin = () -> {};
    private @Nullable Throwable commitFailure;

    /** Quantos {@code COMMIT} passam antes do que falha. */
    private int commitsBeforeTheFailure;

    RecordingTenantContext(List<String> steps) {
      this.steps = steps;
    }

    @Override
    public <T extends @Nullable Object> T call(TenantScope scope, TransactionCallback<T> work) {
      return call(scope, TransactionDefinition.withDefaults(), work);
    }

    @Override
    public <T extends @Nullable Object> T call(
        TenantScope scope, TransactionDefinition transaction, TransactionCallback<T> work) {
      steps.add("begin");
      onBegin.run();
      timeouts.add(transaction.getTimeout());
      try {
        T result = work.doInTransaction(new SimpleTransactionStatus());
        Throwable uncommitted = commitFailure;
        if (uncommitted != null && commitsBeforeTheFailure-- == 0) {
          commitFailure = null;
          if (uncommitted instanceof Error error) {
            throw error;
          }
          throw (RuntimeException) uncommitted;
        }
        steps.add("commit");
        return result;
      } catch (RuntimeException | Error e) {
        crossed.add(e);
        steps.add("rollback");
        throw e;
      }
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
}
