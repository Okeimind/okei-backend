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
 * <p>Na parada, o laço para de reivindicar e tem o prazo da fase do ciclo de vida para terminar o
 * que já reivindicou. O job que passa do prazo é interrompido, e o lease o devolve à fila. O que
 * não começou volta à fila pela mão da parada, sem gastar a tentativa.
 *
 * <p>O agendador não é bean: um {@code TaskScheduler} no contexto tomaria o lugar do agendador das
 * tarefas {@code @Scheduled}.
 */
public class JobPolling implements SmartLifecycle {

  static final String THREAD_PREFIX = "okei-jobs-";

  private static final Logger LOG = LoggerFactory.getLogger(JobPolling.class);

  private final JobRunner runner;
  private final Duration pollInterval;
  private final Duration stopDeadline;
  private final LongSupplier nanoTime;
  private @Nullable Loop loop;

  /**
   * @param stopDeadline prazo da parada, o mesmo da fase do ciclo de vida
   */
  public JobPolling(JobRunner runner, Duration pollInterval, Duration stopDeadline) {
    this(runner, pollInterval, stopDeadline, System::nanoTime);
  }

  /**
   * @param nanoTime relógio monotônico que decide se um job do lote ainda começa
   */
  public JobPolling(
      JobRunner runner, Duration pollInterval, Duration stopDeadline, LongSupplier nanoTime) {
    this.runner = runner;
    this.pollInterval = pollInterval;
    this.stopDeadline = stopDeadline;
    this.nanoTime = nanoTime;
  }

  private record Loop(ScheduledExecutorService executor, JobStop stop) {}

  @Override
  public synchronized void start() {
    if (loop != null) {
      return;
    }
    JobStop stop = new JobStop(stopDeadline, nanoTime);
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

  Duration stopDeadline() {
    return stopDeadline;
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
    boolean interrupted = false;
    try {
      if (!stopping.executor().awaitTermination(stopDeadline.toMillis(), TimeUnit.MILLISECONDS)) {
        LOG.warn("job polling did not finish within the shutdown deadline");
        stopping.executor().shutdownNow();
      }
    } catch (InterruptedException e) {
      stopping.executor().shutdownNow();
      interrupted = true;
    }
    // Só depois da espera: antes dela, o job que ainda cabe no prazo não começaria.
    runner.releaseNotStarted(stopping.stop());
    if (interrupted) {
      Thread.currentThread().interrupt();
    }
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
