package io.github.okeimind.iam.internal;

import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;

/**
 * Grava o último uso a cada intervalo e no desligamento ordenado, num agendador próprio de um
 * thread. O agendador não é bean: um {@code TaskScheduler} no contexto tomaria o lugar do agendador
 * das tarefas {@code @Scheduled}.
 *
 * <p>Para depois do servidor web, que já atendeu as requisições em curso, e antes de o pool fechar,
 * o que só acontece na destruição dos beans.
 */
final class LastUsedFlusher implements SmartLifecycle {

  static final Duration MAX_INTERVAL = Duration.ofMinutes(15);

  /** Abaixo das fases de parada do servidor web do Spring Boot, que ficam em −1024 e −2048. */
  static final int PHASE = SmartLifecycle.DEFAULT_PHASE - 4096;

  static final String THREAD_NAME = "okei-last-used";

  private static final Logger LOG = LoggerFactory.getLogger(LastUsedFlusher.class);

  private final LastUsedAccumulator accumulator;
  private final Duration interval;
  private final Duration stopDeadline;
  private @Nullable ScheduledThreadPoolExecutor executor;

  /**
   * @param interval intervalo entre as gravações, acima de zero e até {@link #MAX_INTERVAL}
   * @param stopDeadline espera máxima pela última gravação
   */
  LastUsedFlusher(LastUsedAccumulator accumulator, Duration interval, Duration stopDeadline) {
    this.accumulator = Objects.requireNonNull(accumulator, "accumulator");
    if (interval.isNegative() || interval.isZero() || interval.compareTo(MAX_INTERVAL) > 0) {
      throw new IllegalArgumentException(
          "okei.iam.last-used.flush-interval must be positive and at most 15 minutes");
    }
    this.interval = interval;
    this.stopDeadline = Objects.requireNonNull(stopDeadline, "stopDeadline");
  }

  @Override
  public synchronized void start() {
    if (executor != null) {
      return;
    }
    ScheduledThreadPoolExecutor created =
        new ScheduledThreadPoolExecutor(
            1, task -> Thread.ofPlatform().name(THREAD_NAME).daemon().unstarted(task));
    created.scheduleWithFixedDelay(
        this::flush, interval.toNanos(), interval.toNanos(), TimeUnit.NANOSECONDS);
    executor = created;
  }

  /** Cancela as próximas rodadas e espera, até o prazo, a em curso e uma última. */
  @Override
  public synchronized void stop() {
    ScheduledThreadPoolExecutor stopping = executor;
    if (stopping == null) {
      return;
    }
    executor = null;
    stopping.execute(this::flush);
    stopping.shutdown();
    try {
      if (!stopping.awaitTermination(stopDeadline.toMillis(), TimeUnit.MILLISECONDS)) {
        LOG.warn("last use of the credentials not fully written within the shutdown deadline");
        stopping.shutdownNow();
      }
    } catch (InterruptedException e) {
      stopping.shutdownNow();
      Thread.currentThread().interrupt();
    }
  }

  @Override
  public synchronized boolean isRunning() {
    return executor != null;
  }

  @Override
  public int getPhase() {
    return PHASE;
  }

  private void flush() {
    try {
      accumulator.flush();
    } catch (RuntimeException e) {
      // Sem isto o agendador cancelaria as próximas rodadas.
      LOG.error("last use flush failed: {}", e.getClass().getName());
    }
  }
}
