package io.github.okeimind.ops.internal.jobs;

import java.time.Duration;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

/**
 * Laço da fila num agendador próprio, de um thread, separado do agendador do Spring que roda as
 * tarefas recorrentes. Com a fila cheia o {@link JobRunner#drain} emenda lotes, e as tarefas
 * recorrentes não esperam por ele.
 *
 * <p>Na parada, o laço para de reivindicar. O que já começou tem o prazo inteiro da fase do ciclo
 * de vida. Quando falta a reserva, a parada devolve à fila os jobs do lote que ainda não começaram,
 * sem gastar a tentativa. O job que passa da fase é interrompido, e o lease o devolve. A devolução
 * é dentro da fase porque depois das fases o pool de conexões fecha.
 *
 * <p>O agendador não é bean: um {@code TaskScheduler} no contexto tomaria o lugar do agendador das
 * tarefas {@code @Scheduled}.
 */
public class JobPolling implements SmartLifecycle {

  static final String THREAD_PREFIX = "okei-jobs-";

  private static final Logger LOG = LoggerFactory.getLogger(JobPolling.class);

  private final JobRunner runner;
  private final Duration pollInterval;
  private final Duration phaseDeadline;
  private final Duration batchDeadline;
  private final Duration releaseReserve;
  private final LongSupplier nanoTime;
  private @Nullable Loop loop;

  /**
   * @param phaseDeadline prazo da fase do ciclo de vida, que cobre a parada inteira
   * @param releaseReserve fim desse prazo guardado para a devolução
   */
  public JobPolling(
      JobRunner runner, Duration pollInterval, Duration phaseDeadline, Duration releaseReserve) {
    this(runner, pollInterval, phaseDeadline, releaseReserve, System::nanoTime);
  }

  /**
   * @param nanoTime relógio monotônico que decide se um job do lote ainda começa
   */
  public JobPolling(
      JobRunner runner,
      Duration pollInterval,
      Duration phaseDeadline,
      Duration releaseReserve,
      LongSupplier nanoTime) {
    this.runner = runner;
    this.pollInterval = pollInterval;
    this.phaseDeadline = phaseDeadline;
    this.batchDeadline = phaseDeadline.minus(releaseReserve);
    this.releaseReserve = releaseReserve;
    this.nanoTime = nanoTime;
  }

  private record Loop(ScheduledExecutorService executor, JobStop stop) {}

  @Override
  public synchronized void start() {
    if (loop != null) {
      return;
    }
    JobStop stop = new JobStop(batchDeadline, nanoTime);
    ThreadPoolTaskScheduler created = new ThreadPoolTaskScheduler();
    created.setPoolSize(1);
    created.setThreadNamePrefix(THREAD_PREFIX);
    created.initialize();
    created.scheduleWithFixedDelay(() -> drain(stop), pollInterval);
    loop = new Loop(created.getScheduledExecutor(), stop);
  }

  /** Para o laço, espera o que ele já reivindicou, até o prazo, e devolve o que não começou. */
  @Override
  public void stop() {
    Loop stopping = requestStop();
    if (stopping != null) {
      awaitEnd(stopping);
    }
  }

  /** Como {@link #stop()}, sem prender os outros beans da mesma fase durante a espera. */
  @Override
  public void stop(Runnable callback) {
    Loop stopping = requestStop();
    if (stopping == null) {
      callback.run();
      return;
    }
    Thread.ofPlatform()
        .name(THREAD_PREFIX + "stop")
        .start(() -> {
          try {
            awaitEnd(stopping);
          } finally {
            callback.run();
          }
        });
  }

  @Override
  public synchronized boolean isRunning() {
    return loop != null;
  }

  Duration batchDeadline() {
    return batchDeadline;
  }

  Duration releaseReserve() {
    return releaseReserve;
  }

  private synchronized @Nullable Loop requestStop() {
    Loop stopping = loop;
    if (stopping != null) {
      stopping.stop().request();
      // Sem interrupção: o job em curso segue, e a próxima volta do laço é cancelada.
      stopping.executor().shutdown();
      loop = null;
    }
    return stopping;
  }

  private void awaitEnd(Loop stopping) {
    long startedAt = System.nanoTime();
    ScheduledExecutorService executor = stopping.executor();
    try {
      boolean ended = await(executor, batchDeadline);
      // Só agora: antes da reserva, o job que ainda cabe no prazo não começaria.
      runner.releaseNotStarted(stopping.stop(), releaseReserve);
      if (ended) {
        return;
      }
      if (await(executor, left(startedAt))) {
        // O lote de uma reivindicação que só voltou do banco depois de a reserva começar.
        runner.releaseNotStarted(stopping.stop(), left(startedAt));
      } else {
        LOG.warn("job polling did not finish within the shutdown deadline");
        executor.shutdownNow();
      }
    } catch (InterruptedException e) {
      executor.shutdownNow();
      runner.releaseNotStarted(stopping.stop(), releaseReserve);
      Thread.currentThread().interrupt();
    }
  }

  private Duration left(long startedAt) {
    return phaseDeadline.minusNanos(System.nanoTime() - startedAt);
  }

  private static boolean await(ScheduledExecutorService executor, Duration limit)
      throws InterruptedException {
    return executor.awaitTermination(limit.toNanos(), TimeUnit.NANOSECONDS);
  }

  private void drain(JobStop stop) {
    try {
      runner.drain(stop);
    } catch (RuntimeException e) {
      // A próxima volta do laço tenta de novo; só a classe vai para o log.
      LOG.error("job polling failed: {}", e.getClass().getName());
    }
  }
}
