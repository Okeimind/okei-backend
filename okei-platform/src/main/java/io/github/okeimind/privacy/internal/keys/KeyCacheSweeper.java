package io.github.okeimind.privacy.internal.keys;

import io.github.okeimind.privacy.KeyService;
import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

/**
 * Varredura dos caches do {@link KeyService} num agendador próprio, de um thread: remove e zera as
 * entradas vencidas sem esperar alguém pedir o mesmo {@code key_ref}. Ao parar, esvazia e zera os
 * caches.
 *
 * <p>O agendador não é bean: um {@code TaskScheduler} no contexto tomaria o lugar do agendador das
 * tarefas {@code @Scheduled}.
 */
public final class KeyCacheSweeper implements SmartLifecycle {

  public static final Duration INTERVAL = Duration.ofSeconds(1);
  static final String THREAD_PREFIX = "okei-key-cache-";

  private static final Logger LOG = LoggerFactory.getLogger(KeyCacheSweeper.class);

  private final KeyService keys;
  private final Duration interval;
  private ThreadPoolTaskScheduler scheduler;

  public KeyCacheSweeper(KeyService keys, Duration interval) {
    this.keys = keys;
    this.interval = interval;
  }

  @Override
  public synchronized void start() {
    if (scheduler != null) {
      return;
    }
    ThreadPoolTaskScheduler created = new ThreadPoolTaskScheduler();
    created.setPoolSize(1);
    created.setThreadNamePrefix(THREAD_PREFIX);
    created.setDaemon(true);
    created.initialize();
    created.scheduleWithFixedDelay(this::sweep, interval);
    scheduler = created;
  }

  @Override
  public synchronized void stop() {
    if (scheduler != null) {
      scheduler.shutdown();
      scheduler = null;
    }
    keys.clearCaches();
  }

  @Override
  public synchronized boolean isRunning() {
    return scheduler != null;
  }

  private void sweep() {
    try {
      keys.sweepCaches();
    } catch (RuntimeException e) {
      // A próxima volta tenta de novo; só a classe vai para o log.
      LOG.error("key cache sweep failed: {}", e.getClass().getName());
    }
  }
}
