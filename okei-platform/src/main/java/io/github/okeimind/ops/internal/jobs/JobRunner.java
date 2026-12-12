package io.github.okeimind.ops.internal.jobs;

import io.github.okeimind.ops.Job;
import io.github.okeimind.ops.JobHandler;
import io.github.okeimind.ops.JobQueue;
import io.github.okeimind.ops.PermanentJobFailureException;
import io.github.okeimind.ops.internal.jobs.JobStore.ClaimedJob;
import io.github.okeimind.ops.internal.jobs.JobStore.StoredJob;
import java.time.Clock;
import java.time.Duration;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Laço de execução: reivindica um lote por tipo, abre o contexto {@code account} de cada job, chama
 * o tratador e conclui o job na mesma transação. Em falha, desfaz a transação e, numa nova,
 * reagenda o job com backoff ou o deixa em {@code failed} quando as tentativas acabam. Com {@link
 * PermanentJobFailureException}, o job vai a {@code failed} na hora, com a classe da causa.
 */
public class JobRunner {

  private static final Logger LOG = LoggerFactory.getLogger(JobRunner.class);

  static final String LEASE_EXPIRED = "lease expired";

  private final JobStore store;
  private final TransactionTemplate transactions;
  private final Map<String, JobHandler> handlers;
  private final Clock clock;
  private final Backoff backoff;
  private final int batchSize;
  private final Duration lease;

  public JobRunner(
      JobStore store,
      TransactionTemplate transactions,
      Collection<JobHandler> handlers,
      Clock clock,
      Backoff backoff,
      int batchSize,
      Duration lease) {
    this.store = store;
    this.transactions = transactions;
    this.handlers = byType(handlers);
    this.clock = clock;
    this.backoff = backoff;
    this.batchSize = batchSize;
    this.lease = lease;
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
    JobHandler handler = handlers.get(type);
    if (handler == null) {
      throw new IllegalArgumentException("no handler for job type " + type);
    }
    var claimed = store.claim(type, batchSize, lease);
    for (ClaimedJob job : claimed) {
      process(handler, job);
    }
    return claimed.size();
  }

  /** Repete {@link #runOnce()} enquanto algum tipo devolver o lote cheio. */
  public void drain() {
    boolean full;
    do {
      full = false;
      for (String type : handlers.keySet()) {
        full |= runOnce(type) == batchSize;
      }
    } while (full);
  }

  private void process(JobHandler handler, ClaimedJob claimed) {
    try {
      transactions.executeWithoutResult(status -> execute(handler, claimed));
    } catch (LeaseLostException e) {
      LOG.warn("job {} of type {} lost its lease before finishing", claimed.id(), claimed.type());
    } catch (HandlerFailedException e) {
      recordFailure(claimed, e.getCause());
    } catch (RuntimeException e) {
      recordFailure(claimed, e);
    }
  }

  private void execute(JobHandler handler, ClaimedJob claimed) {
    store.openAccountContext(claimed.tenant());
    StoredJob stored = store.find(claimed.id()).orElseThrow(LeaseLostException::new);
    if (!"running".equals(stored.status()) || stored.attempts() != claimed.attempt()) {
      throw new LeaseLostException();
    }
    if (claimed.attempt() > stored.maxAttempts()) {
      // A última tentativa não terminou dentro do lease: o worker morreu ou travou.
      store.fail(claimed.id(), claimed.attempt(), clock.instant(), LEASE_EXPIRED);
      LOG.warn("job {} of type {} failed: lease expired", claimed.id(), claimed.type());
      return;
    }
    Job job =
        new Job(claimed.id(), stored.type(), claimed.tenant(), stored.payload(), claimed.attempt());
    try {
      handler.handle(job);
    } catch (Exception e) {
      throw new HandlerFailedException(e);
    }
    if (!store.complete(claimed.id(), claimed.attempt(), clock.instant())) {
      throw new LeaseLostException();
    }
  }

  private void recordFailure(ClaimedJob claimed, Throwable failure) {
    boolean permanent = failure instanceof PermanentJobFailureException;
    Throwable recorded = permanent && failure.getCause() != null ? failure.getCause() : failure;
    String error = recorded.getClass().getName();
    try {
      transactions.executeWithoutResult(status -> {
        store.openAccountContext(claimed.tenant());
        StoredJob stored = store.find(claimed.id()).orElse(null);
        if (stored == null) {
          return;
        }
        if (permanent || claimed.attempt() >= stored.maxAttempts()) {
          store.fail(claimed.id(), claimed.attempt(), clock.instant(), error);
          LOG.warn(
              "job {} of type {} failed after {} attempts: {}",
              claimed.id(),
              claimed.type(),
              claimed.attempt(),
              error);
        } else {
          store.reschedule(
              claimed.id(), claimed.attempt(), backoff.after(claimed.attempt()), error);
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

  private static Map<String, JobHandler> byType(Collection<JobHandler> handlers) {
    Map<String, JobHandler> byType = new LinkedHashMap<>();
    for (JobHandler handler : handlers) {
      String type = handler.type();
      if (type == null || !JobQueue.TYPE_FORMAT.matcher(type).matches()) {
        throw new IllegalStateException("invalid job type in " + handler.getClass().getName());
      }
      JobHandler previous = byType.putIfAbsent(type, handler);
      if (previous != null) {
        throw new IllegalStateException("two handlers for job type " + type);
      }
    }
    return Map.copyOf(byType);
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
}
