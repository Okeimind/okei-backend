package io.github.okeimind.ops.internal.jobs;

import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

/**
 * Laço da fila num agendador próprio, de um thread, separado do agendador do Spring que roda as
 * tarefas recorrentes. Com a fila cheia o {@link JobRunner#drain} emenda lotes, e as tarefas
 * recorrentes não esperam por ele.
 *
 * <p>O agendador não é bean: um {@code TaskScheduler} no contexto tomaria o lugar do agendador das
 * tarefas {@code @Scheduled}.
 */
public class JobPolling implements SmartLifecycle {

  static final String THREAD_PREFIX = "okei-jobs-";

  private static final Logger LOG = LoggerFactory.getLogger(JobPolling.class);

  private final JobRunner runner;
  private final Duration pollInterval;
  private ThreadPoolTaskScheduler scheduler;

  public JobPolling(JobRunner runner, Duration pollInterval) {
    this.runner = runner;
    this.pollInterval = pollInterval;
  }

  @Override
  public synchronized void start() {
    if (scheduler != null) {
      return;
    }
    ThreadPoolTaskScheduler created = new ThreadPoolTaskScheduler();
    created.setPoolSize(1);
    created.setThreadNamePrefix(THREAD_PREFIX);
    created.initialize();
    created.scheduleWithFixedDelay(this::drain, pollInterval);
    scheduler = created;
  }

  @Override
  public synchronized void stop() {
    if (scheduler != null) {
      scheduler.shutdown();
      scheduler = null;
    }
  }

  @Override
  public synchronized boolean isRunning() {
    return scheduler != null;
  }

  private void drain() {
    try {
      runner.drain();
    } catch (RuntimeException e) {
      // A próxima volta do laço tenta de novo; só a classe vai para o log.
      LOG.error("job polling failed: {}", e.getClass().getName());
    }
  }
}
