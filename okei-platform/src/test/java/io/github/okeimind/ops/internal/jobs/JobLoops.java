package io.github.okeimind.ops.internal.jobs;

import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/** Laço da fila com o relógio e o momento da parada escolhidos pelo teste. */
public final class JobLoops {

  private JobLoops() {}

  public static JobPolling polling(
      JobRunner runner, Duration pollInterval, Duration phaseDeadline, LongSupplier nanoTime) {
    return polling(runner, pollInterval, phaseDeadline, Duration.ofSeconds(5), nanoTime);
  }

  public static JobPolling polling(
      JobRunner runner,
      Duration pollInterval,
      Duration phaseDeadline,
      Duration releaseReserve,
      LongSupplier nanoTime) {
    return new JobPolling(runner, pollInterval, phaseDeadline, releaseReserve, nanoTime);
  }

  /**
   * Espera a parada pedida com retorno chegar à espera pelo laço. O que ela fizesse antes dessa
   * espera já estaria feito, por mais lenta que a máquina esteja.
   */
  public static void awaitStopWaitingForTheLoop() throws InterruptedException {
    long giveUp = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
    while (System.nanoTime() < giveUp) {
      boolean waiting =
          Thread.getAllStackTraces().entrySet().stream()
              .filter(thread -> thread.getKey().getName().equals(JobPolling.THREAD_PREFIX + "stop"))
              .flatMap(thread -> Arrays.stream(thread.getValue()))
              .anyMatch(frame -> frame.getMethodName().equals("awaitTermination"));
      if (waiting) {
        return;
      }
      Thread.sleep(5);
    }
    throw new AssertionError("the stop did not reach the wait for the loop");
  }

  /**
   * Um lote: o laço começa os jobs nesta thread enquanto a outra os devolve. As duas saem juntas de
   * uma barreira, com o lote já reivindicado.
   */
  public static void startWhileReleasing(JobRunner runner, ExecutorService other) throws Exception {
    CyclicBarrier claimed = new CyclicBarrier(2);
    StopAtTheBarrier raced = new StopAtTheBarrier(claimed);
    Future<?> releasing =
        other.submit(() -> {
          claimed.await(30, TimeUnit.SECONDS);
          runner.releaseNotStarted(raced, Duration.ofMinutes(1));
          return null;
        });
    runner.drain(raced);
    releasing.get(30, TimeUnit.SECONDS);
  }

  /** Solta a outra thread assim que o lote entra. */
  private static final class StopAtTheBarrier extends JobStop {
    private final CyclicBarrier claimed;

    private StopAtTheBarrier(CyclicBarrier claimed) {
      super(Duration.ofMinutes(1), System::nanoTime);
      this.claimed = claimed;
    }

    @Override
    void batch(List<JobClaim> batch) {
      super.batch(batch);
      try {
        claimed.await(30, TimeUnit.SECONDS);
      } catch (Exception e) {
        throw new IllegalStateException(e);
      }
    }
  }
}
