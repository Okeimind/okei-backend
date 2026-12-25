package io.github.okeimind.ops.internal.jobs;

import io.github.okeimind.ops.EphemeralValue;
import io.github.okeimind.ops.Job;
import io.github.okeimind.ops.JobHandler;
import io.github.okeimind.ops.JobQueue;
import io.github.okeimind.ops.PermanentJobFailureException;
import io.github.okeimind.ops.PhasedJobHandler;
import io.github.okeimind.ops.TypedJobHandler;
import io.github.okeimind.ops.internal.jobs.JobStore.ClaimedJob;
import io.github.okeimind.ops.internal.jobs.JobStore.StoredJob;
import io.github.okeimind.tenancy.TenantContext;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.util.Collection;
import java.util.Collections;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.DefaultTransactionDefinition;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Laço de execução: percorre os tipos na ordem de {@link JobTypeOrder}, reivindica um lote por tipo
 * e roda cada job no {@link TenantContext}, com o escopo {@code account} do próprio job, chamando o
 * tratador e concluindo o job na mesma transação. Em falha, desfaz a transação e, numa nova,
 * reagenda o job com backoff ou o deixa em {@code failed} quando as tentativas acabam. Um job cujo
 * tenant não fecha não chega ao tratador e segue o mesmo caminho de falha. Com {@link
 * PermanentJobFailureException}, o job vai a {@code failed} na hora, com a classe da causa.
 *
 * <p>O tratador {@link PhasedJobHandler} roda em três fases: a transação que prepara, a chamada sem
 * transação nem conexão, e a transação que conclui o job com o token de lease e grava o resultado.
 * O valor que passa entre as fases fica numa variável local desta classe e é descartado no fim.
 * Esses jobs são reivindicados um a um, para o lease de cada um contar só o tempo dele.
 *
 * <p>O job de uma transação só é reivindicado em lote. Cada um começa ou é devolvido à fila pela
 * parada, nunca os dois ({@link JobClaim}). As transições da fila contam com o isolamento {@code
 * READ COMMITTED}, o padrão do banco.
 */
public class JobRunner {

  private static final Logger LOG = LoggerFactory.getLogger(JobRunner.class);

  static final String LEASE_EXPIRED = "lease expired";

  /** Devoluções na parada, por tipo de job e resultado. */
  public static final String RELEASES_METRIC = "okei.jobs.releases";

  /** Teto da transação de cada devolução, em segundos: uma linha travada não segura as outras. */
  private static final int RELEASE_TIMEOUT_SECONDS = 2;

  private final JobStore store;
  private final TenantContext tenants;
  private final Map<String, TypedJobHandler> handlers;
  private final Clock clock;
  private final Backoff backoff;
  private final int batchSize;
  private final Duration lease;
  private final LongSupplier nanoTime;
  private final MeterRegistry registry;

  public JobRunner(
      JobStore store,
      TenantContext tenants,
      Collection<? extends TypedJobHandler> handlers,
      Clock clock,
      Backoff backoff,
      int batchSize,
      Duration lease) {
    this(store, tenants, handlers, clock, backoff, batchSize, lease, new SimpleMeterRegistry());
  }

  public JobRunner(
      JobStore store,
      TenantContext tenants,
      Collection<? extends TypedJobHandler> handlers,
      Clock clock,
      Backoff backoff,
      int batchSize,
      Duration lease,
      MeterRegistry registry) {
    this(store, tenants, handlers, clock, backoff, batchSize, lease, System::nanoTime, registry);
  }

  JobRunner(
      JobStore store,
      TenantContext tenants,
      Collection<? extends TypedJobHandler> handlers,
      Clock clock,
      Backoff backoff,
      int batchSize,
      Duration lease,
      LongSupplier nanoTime) {
    this(
        store,
        tenants,
        handlers,
        clock,
        backoff,
        batchSize,
        lease,
        nanoTime,
        new SimpleMeterRegistry());
  }

  /**
   * @param nanoTime relógio monotônico, em nanossegundos, que mede quanto do lease já passou
   */
  JobRunner(
      JobStore store,
      TenantContext tenants,
      Collection<? extends TypedJobHandler> handlers,
      Clock clock,
      Backoff backoff,
      int batchSize,
      Duration lease,
      LongSupplier nanoTime,
      MeterRegistry registry) {
    this.store = store;
    this.tenants = tenants;
    this.handlers = byType(handlers);
    this.clock = clock;
    this.backoff = backoff;
    this.batchSize = batchSize;
    this.lease = lease;
    this.nanoTime = nanoTime;
    this.registry = registry;
    for (TypedJobHandler handler : this.handlers.values()) {
      if (handler instanceof PhasedJobHandler<?, ?> phased) {
        requireLeaseLongerThanTheDeadlines(phased, lease);
      }
    }
  }

  public Set<String> types() {
    return handlers.keySet();
  }

  /** Busca e executa um lote de cada tipo. Devolve quantos jobs reivindicou. */
  public int runOnce() {
    int claimed = 0;
    for (String type : handlers.keySet()) {
      claimed += runOnce(type);
    }
    return claimed;
  }

  /** Busca e executa um lote do tipo. Devolve quantos jobs reivindicou. */
  public int runOnce(String type) {
    return runOnce(type, neverRequested());
  }

  /** Para quem chama o laço direto, sem parada. */
  private static JobStop neverRequested() {
    return new JobStop(Duration.ZERO, () -> 0L);
  }

  private int runOnce(String type, JobStop stop) {
    TypedJobHandler handler = handlers.get(type);
    if (handler == null) {
      throw new IllegalArgumentException("no handler for job type " + type);
    }
    if (stop.requested()) {
      return 0;
    }
    return switch (handler) {
      case JobHandler single -> {
        var claimed = store.claim(type, batchSize, lease).stream().map(JobClaim::new).toList();
        stop.batch(claimed);
        for (JobClaim claim : claimed) {
          if (stop.expired()) {
            // Não começa o que não termina: a parada devolve o resto do lote à fila.
            break;
          }
          if (claim.start()) {
            ClaimedJob job = claim.job();
            process(job, () -> tenants.run(job.scope(), status -> execute(single, job)));
          }
        }
        yield claimed.size();
      }
      case PhasedJobHandler<?, ?> phased -> runPhasedOneByOne(type, phased, stop);
    };
  }

  /**
   * Reivindica um job por vez, até o tamanho do lote. Com o lote inteiro reivindicado de uma vez, o
   * lease do último correria durante as chamadas externas dos anteriores.
   */
  private int runPhasedOneByOne(String type, PhasedJobHandler<?, ?> handler, JobStop stop) {
    if (TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalStateException("three-phase jobs do not run inside an open transaction");
    }
    int count = 0;
    while (count < batchSize && !stop.requested()) {
      // Antes da reivindicação: a medida nunca é menor que o tempo já gasto do lease no banco.
      long claimedAt = nanoTime.getAsLong();
      var claimed = store.claim(type, 1, lease);
      if (claimed.isEmpty()) {
        break;
      }
      ClaimedJob job = claimed.getFirst();
      process(job, () -> runPhases(handler, job, claimedAt));
      count++;
    }
    return count;
  }

  /**
   * Repete {@link #runOnce()} enquanto algum tipo devolver o lote cheio. Depois do pedido de parada
   * não há reivindicação nova: o lote em curso termina o que couber no prazo, e os jobs de três
   * fases que faltam ficam pendentes.
   */
  void drain(JobStop stop) {
    boolean full;
    do {
      full = false;
      for (String type : handlers.keySet()) {
        full |= runOnce(type, stop) == batchSize;
      }
    } while (full && !stop.requested());
  }

  /**
   * Devolve à fila, sem gastar a tentativa, os jobs do lote que não começaram. Cada um vai numa
   * transação própria, no escopo da conta dele. Se a devolução falhar, ou se o tempo {@code within}
   * acabar antes dela, o job fica como numa queda: o lease vence e ele volta à fila com a tentativa
   * gasta.
   */
  void releaseNotStarted(JobStop stop, Duration within) {
    long startedAt = nanoTime.getAsLong();
    for (JobClaim claim : stop.batch()) {
      if (claim.release()) {
        release(claim.job(), within.minusNanos(nanoTime.getAsLong() - startedAt));
      }
    }
  }

  private void release(ClaimedJob job, Duration left) {
    ReleaseResult result;
    try {
      if (!left.isPositive()) {
        throw new ReleaseReserveSpentException();
      }
      var transaction = new DefaultTransactionDefinition();
      transaction.setTimeout(Math.clamp(left.toSeconds(), 1, RELEASE_TIMEOUT_SECONDS));
      boolean released = tenants.call(job.scope(), transaction, status -> store.release(job));
      result = released ? ReleaseResult.RELEASED : ReleaseResult.REFUSED;
      LOG.info("job {} of type {} did not start: {}", job.id(), job.type(), result.label);
    } catch (RuntimeException e) {
      result = ReleaseResult.FAILED;
      LOG.warn(
          "job {} of type {} did not start: {}, {}",
          job.id(),
          job.type(),
          result.label,
          e.getClass().getName());
    }
    registry.counter(RELEASES_METRIC, "type", job.type(), "result", result.label).increment();
  }

  /** A reserva acabou: o banco nem é chamado, para a parada não passar do prazo. */
  static final class ReleaseReserveSpentException extends RuntimeException {
    ReleaseReserveSpentException() {
      super("release reserve spent", null, false, false);
    }
  }

  private enum ReleaseResult {
    RELEASED("released"),
    /** O lease já era de outra reivindicação. */
    REFUSED("refused"),
    FAILED("failed");

    private final String label;

    ReleaseResult(String label) {
      this.label = label;
    }
  }

  private void process(ClaimedJob claimed, Runnable work) {
    try {
      work.run();
    } catch (LeaseLostException e) {
      LOG.warn("job {} of type {} lost its lease before finishing", claimed.id(), claimed.type());
    } catch (HandlerFailedException e) {
      recordFailure(claimed, e.getCause());
    } catch (PhaseFailedException e) {
      if (e.failure instanceof Error error) {
        logError(claimed, error.getClass().getName());
        throw new PhaseError(error);
      }
      recordFailure(claimed, e.failure);
    } catch (RuntimeException e) {
      recordFailure(claimed, e);
    }
  }

  private void execute(JobHandler handler, ClaimedJob claimed) {
    Job job = start(claimed).orElse(null);
    if (job == null) {
      return;
    }
    try {
      handler.handle(job);
    } catch (Exception e) {
      throw new HandlerFailedException(e);
    }
    if (!store.complete(claimed, clock.instant())) {
      throw new LeaseLostException();
    }
  }

  /** Confere o lease e monta o job. Vazio se as tentativas acabaram e o job foi encerrado. */
  private Optional<Job> start(ClaimedJob claimed) {
    StoredJob stored = ownedJob(claimed);
    if (claimed.attempt() > stored.maxAttempts()) {
      // A última tentativa não terminou dentro do lease: o worker morreu ou travou.
      store.fail(claimed, clock.instant(), LEASE_EXPIRED);
      LOG.warn("job {} of type {} failed: lease expired", claimed.id(), claimed.type());
      return Optional.empty();
    }
    return Optional.of(
        new Job(
            claimed.id(), stored.type(), claimed.tenant(), stored.payload(), claimed.attempt()));
  }

  /** Lê o job e recusa o que já foi reivindicado por outro worker ou já terminou. */
  private StoredJob ownedJob(ClaimedJob claimed) {
    StoredJob stored = store.find(claimed.id()).orElseThrow(LeaseLostException::new);
    if (!isRunning(stored) || stored.attempts() != claimed.attempt()) {
      throw new LeaseLostException();
    }
    return stored;
  }

  private <V, R> void runPhases(
      PhasedJobHandler<V, R> handler, ClaimedJob claimed, long claimedAt) {
    // Guardado assim que prepare devolve: o descarte vale também quando a primeira fase falha
    // depois disso, na segunda conferência do lease ou no COMMIT.
    var held = new AtomicReference<@Nullable EphemeralValue<V>>();
    try {
      Job job =
          transaction(claimed, handler.prepareDeadline(), status -> prepare(handler, claimed, held))
              .orElse(null);
      EphemeralValue<V> value = held.get();
      if (job == null || value == null) {
        return;
      }
      if (nanoTime.getAsLong() - claimedAt >= lease.toNanos()) {
        // Outro worker já pode ter o job. A chamada sairia fora da reserva.
        throw new LeaseLostException();
      }
      R result =
          phase(() -> Objects.requireNonNull(handler.call(job, value), "result of the call"));
      transaction(
          claimed,
          handler.applyDeadline(),
          status -> {
            // Concluir primeiro prende a linha do job e confere o token: sem o lease, o tratador
            // não chega a gravar. Se ele falhar, a conclusão é desfeita junto.
            if (!store.complete(claimed, clock.instant())) {
              throw new LeaseLostException();
            }
            return phase(() -> {
              handler.apply(job, value, result);
              return true;
            });
          });
    } finally {
      EphemeralValue<V> value = held.get();
      if (value != null) {
        value.discard();
      }
    }
  }

  private <V> Optional<Job> prepare(
      PhasedJobHandler<V, ?> handler,
      ClaimedJob claimed,
      AtomicReference<@Nullable EphemeralValue<V>> held) {
    Optional<Job> started = start(claimed);
    if (started.isEmpty()) {
      return started;
    }
    held.set(
        phase(() ->
            Objects.requireNonNull(handler.prepare(started.get()), "value of the first phase")));
    // De novo, depois do tratador: se o lease venceu enquanto ele gravava e outro worker pegou o
    // job, o que esta tentativa gravou não pode ir ao COMMIT por cima da tentativa nova.
    ownedJob(claimed);
    return started;
  }

  /**
   * Roda a transação de uma fase. O que sobe do {@code COMMIT}, como a exceção de um {@code
   * afterCommit}, passa fora de {@link #phase} e sai daqui com o mesmo embrulho: só a classe chega
   * ao log, à fila e ao agendador.
   */
  private <T> T transaction(ClaimedJob claimed, Duration deadline, TransactionCallback<T> work) {
    try {
      return tenants.call(claimed.scope(), transactionWithin(deadline), work);
    } catch (LeaseLostException | PhaseFailedException e) {
      throw e;
    } catch (Throwable e) {
      throw new PhaseFailedException(e);
    }
  }

  private static <T> T phase(Callable<T> work) {
    try {
      return work.call();
    } catch (Throwable e) {
      throw new PhaseFailedException(e);
    }
  }

  private static TransactionDefinition transactionWithin(Duration deadline) {
    var definition = new DefaultTransactionDefinition();
    definition.setTimeout(Math.toIntExact(wholeSeconds(deadline).toSeconds()));
    return definition;
  }

  /** O prazo da transação é contado em segundos: a fração sobe. */
  private static Duration wholeSeconds(Duration deadline) {
    return Duration.ofSeconds(deadline.plusMillis(999).toSeconds());
  }

  private static void requireLeaseLongerThanTheDeadlines(
      PhasedJobHandler<?, ?> handler, Duration lease) {
    Duration prepare = handler.prepareDeadline();
    Duration call = handler.callDeadline();
    Duration apply = handler.applyDeadline();
    if (!prepare.isPositive() || !call.isPositive() || !apply.isPositive()) {
      throw new IllegalStateException(
          "the deadlines of job type " + handler.type() + " must be positive");
    }
    if (lease.compareTo(wholeSeconds(prepare).plus(call).plus(wholeSeconds(apply))) <= 0) {
      throw new IllegalStateException(
          "okei.jobs.lease must be longer than the sum of the deadlines of job type "
              + handler.type());
    }
  }

  /**
   * A classe do {@link Error} vai para o log antes de qualquer acesso ao banco, que pode estar fora
   * do ar ou sem responder. O {@link Error} pode ter subido depois do {@code COMMIT} que concluiu o
   * job, e por isso uma segunda linha diz como o job ficou. A leitura que falha não esconde o
   * {@link Error} original.
   */
  private void logError(ClaimedJob claimed, String error) {
    LOG.error("job {} of type {} ended with {}", claimed.id(), claimed.type(), error);
    StoredJob stored;
    try {
      stored = tenants.call(claimed.scope(), status -> store.find(claimed.id()).orElse(null));
    } catch (RuntimeException | Error e) {
      LOG.warn(
          "job {} of type {} may still hold its lease, its state could not be read: {}",
          claimed.id(),
          claimed.type(),
          e.getClass().getName());
      return;
    }
    if (stored != null && stored.attempts() == claimed.attempt() && isRunning(stored)) {
      LOG.warn("job {} of type {} keeps its lease", claimed.id(), claimed.type());
    } else {
      logNotRecorded(claimed, stored, error);
    }
  }

  /** A falha que a fila não gravou: o job já tinha terminado, ou já é de outra reivindicação. */
  private static void logNotRecorded(ClaimedJob claimed, @Nullable StoredJob stored, String error) {
    if (stored != null && stored.attempts() == claimed.attempt() && isDone(stored)) {
      LOG.error(
          "job {} of type {} is done, and something failed after its commit: {}",
          claimed.id(),
          claimed.type(),
          error);
    } else {
      LOG.warn(
          "job {} of type {} lost its lease before its failure was recorded: {}",
          claimed.id(),
          claimed.type(),
          error);
    }
  }

  private static boolean isRunning(StoredJob stored) {
    return "running".equals(stored.status());
  }

  private static boolean isDone(StoredJob stored) {
    return "done".equals(stored.status());
  }

  private void recordFailure(ClaimedJob claimed, Throwable failure) {
    boolean permanent = failure instanceof PermanentJobFailureException;
    Throwable recorded = permanent && failure.getCause() != null ? failure.getCause() : failure;
    String error = recorded.getClass().getName();
    try {
      tenants.run(
          claimed.scope(),
          status -> {
            StoredJob stored = store.find(claimed.id()).orElse(null);
            if (stored == null) {
              return;
            }
            boolean last = permanent || claimed.attempt() >= stored.maxAttempts();
            boolean accepted =
                last
                    ? store.fail(claimed, clock.instant(), error)
                    : store.reschedule(claimed, backoff.after(claimed.attempt()), error);
            if (!accepted) {
              logNotRecorded(claimed, stored, error);
            } else if (last) {
              LOG.warn(
                  "job {} of type {} failed after {} attempts: {}",
                  claimed.id(),
                  claimed.type(),
                  claimed.attempt(),
                  error);
            } else {
              LOG.info(
                  "job {} of type {} failed on attempt {}: {}",
                  claimed.id(),
                  claimed.type(),
                  claimed.attempt(),
                  error);
            }
          });
    } catch (RuntimeException e) {
      // O lease vence e o job volta à fila; nada se perde.
      LOG.error(
          "could not record the failure of job {} of type {}: {}",
          claimed.id(),
          claimed.type(),
          e.getClass().getName());
    }
  }

  private static Map<String, TypedJobHandler> byType(
      Collection<? extends TypedJobHandler> handlers) {
    Map<String, TypedJobHandler> byType = new TreeMap<>(new JobTypeOrder());
    for (TypedJobHandler handler : handlers) {
      String type = handler.type();
      if (type == null || !JobQueue.TYPE_FORMAT.matcher(type).matches()) {
        throw new IllegalStateException("invalid job type in " + handler.getClass().getName());
      }
      if (handler instanceof JobHandler && handler instanceof PhasedJobHandler) {
        throw new IllegalStateException("two execution modes for job type " + type);
      }
      TypedJobHandler previous = byType.putIfAbsent(type, handler);
      if (previous != null) {
        throw new IllegalStateException("two handlers for job type " + type);
      }
    }
    return Collections.unmodifiableMap(byType);
  }

  /** O job já não pertence a este worker: a transação é desfeita sem registrar falha. */
  static final class LeaseLostException extends RuntimeException {
    LeaseLostException() {
      super("job lease lost", null, false, false);
    }
  }

  /** Embrulha a exceção do tratador para a transação ser desfeita. */
  static final class HandlerFailedException extends RuntimeException {
    HandlerFailedException(Exception cause) {
      super(cause);
    }
  }

  /**
   * Leva a falha de uma fase para fora da transação. A exceção do tratador fica num campo, e não na
   * causa: o gerenciador de transação registra a exceção que atravessa a transação quando o
   * rollback falha, e a mensagem do tratador pode trazer o valor da primeira fase.
   */
  static final class PhaseFailedException extends RuntimeException {
    private final transient Throwable failure;

    PhaseFailedException(Throwable failure) {
      super("job phase failed", null, false, false);
      this.failure = failure;
    }
  }

  /**
   * O {@link Error} de uma fase, já fora da transação, sem a mensagem nem a causa: quem o recebe é
   * o agendador, que registra a exceção inteira. Fica a classe do original e a pilha dele. O job
   * segue com o lease, como numa queda.
   */
  static final class PhaseError extends Error {
    PhaseError(Error original) {
      super("job phase ended with " + original.getClass().getName(), null, false, true);
      setStackTrace(original.getStackTrace());
    }
  }
}
