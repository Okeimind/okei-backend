package io.github.okeimind.ops.internal.jobs;

import io.github.okeimind.ops.internal.jobs.JobStore.ClaimedJob;
import io.github.okeimind.tenancy.TenantContext;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.DefaultTransactionDefinition;

/**
 * Devolve à fila, na parada, os jobs do lote que não começaram, sem gastar a tentativa. Cada um vai
 * numa transação própria, no escopo da conta dele.
 *
 * <p>O tempo é da parada, e não do pool: a espera pela conexão e o prazo da transação são daqui, e
 * os jobs em curso ficam com os deles. A chamada roda noutra thread, para o banco que parou de
 * responder não prender a parada. A devolução que falha ou não cabe deixa o job como numa queda: o
 * lease vence e ele volta à fila com a tentativa gasta.
 */
final class JobReleaser {

  /** Devoluções na parada, por tipo de job e resultado. */
  static final String METRIC = "okei.jobs.releases";

  static final Duration CONNECTION_WAIT = Duration.ofSeconds(1);

  /** Teto da transação de cada devolução: uma linha travada não segura as outras. */
  static final Duration TRANSACTION_LIMIT = Duration.ofSeconds(2);

  private static final Logger LOG = LoggerFactory.getLogger(JobReleaser.class);

  private final JobStore store;
  private final TenantContext tenants;
  private final LongSupplier nanoTime;
  private final MeterRegistry registry;

  JobReleaser(
      JobStore store, TenantContext tenants, LongSupplier nanoTime, MeterRegistry registry) {
    this.store = store;
    this.tenants = tenants;
    this.nanoTime = nanoTime;
    this.registry = registry;
  }

  /**
   * @param within tempo de todas as devoluções; a que não cabe não é tentada
   */
  void releaseNotStarted(JobStop stop, Duration within) {
    long startedAt = nanoTime.getAsLong();
    for (JobClaim claim : stop.batch()) {
      if (claim.release()) {
        release(claim.job(), within, within.minusNanos(nanoTime.getAsLong() - startedAt));
      }
    }
  }

  private void release(ClaimedJob job, Duration within, Duration left) {
    Result result;
    try {
      result = call(job, within, left) ? Result.RELEASED : Result.REFUSED;
      LOG.info("job {} of type {} did not start: {}", job.id(), job.type(), result.label);
    } catch (InterruptedException e) {
      result = failed(job, e);
      Thread.currentThread().interrupt();
    } catch (ExecutionException e) {
      result = failed(job, e.getCause() == null ? e : e.getCause());
    } catch (TimeoutException | RuntimeException e) {
      result = failed(job, e);
    }
    registry.counter(METRIC, "type", job.type(), "result", result.label).increment();
  }

  private static Result failed(ClaimedJob job, Throwable failure) {
    LOG.warn(
        "job {} of type {} did not start: {}, {}",
        job.id(),
        job.type(),
        Result.FAILED.label,
        failure.getClass().getName());
    return Result.FAILED;
  }

  private boolean call(ClaimedJob job, Duration within, Duration left)
      throws InterruptedException, ExecutionException, TimeoutException {
    if (!left.isPositive()) {
      throw new TimeoutException();
    }
    Duration limit = min(TRANSACTION_LIMIT, min(left, within.minus(CONNECTION_WAIT)));
    var transaction = new DefaultTransactionDefinition();
    transaction.setTimeout(Math.toIntExact(Math.max(1, limit.toSeconds())));
    CountDownLatch opened = new CountDownLatch(1);
    var releasing =
        new FutureTask<Boolean>(() ->
            tenants.call(
                job.scope(),
                transaction,
                status -> {
                  opened.countDown();
                  return store.release(job);
                }));
    Thread.ofPlatform().daemon().name(JobPolling.THREAD_PREFIX + "release").start(releasing);
    Duration wait = min(CONNECTION_WAIT, left);
    try {
      return releasing.get(wait.toNanos(), TimeUnit.NANOSECONDS);
    } catch (TimeoutException e) {
      if (opened.getCount() > 0) {
        throw e;
      }
      return releasing.get(min(limit, left.minus(wait)).toNanos(), TimeUnit.NANOSECONDS);
    } finally {
      releasing.cancel(true);
    }
  }

  private static Duration min(Duration one, Duration other) {
    return one.compareTo(other) <= 0 ? one : other;
  }

  private enum Result {
    RELEASED("released"),
    /** O lease já era de outra reivindicação. */
    REFUSED("refused"),
    FAILED("failed");

    private final String label;

    Result(String label) {
      this.label = label;
    }
  }
}
