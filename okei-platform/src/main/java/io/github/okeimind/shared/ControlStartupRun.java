package io.github.okeimind.shared;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.context.Lifecycle;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

/**
 * Primeira rodada de um controle periódico depois da subida, pelo tempo que falta desde a última
 * conclusão gravada ({@link ControlRuns}): o intervalo menos o tempo decorrido, nunca menos que
 * zero. Sem conclusão gravada, ou com o intervalo já vencido, a rodada sai logo. O agendamento
 * normal do controle continua valendo.
 *
 * <p>Sem isto, um {@code worker} que reinicia sempre antes de completar o intervalo nunca rodaria o
 * controle. Por isso nenhuma propriedade desliga esta rodada.
 *
 * <p>Tudo começa depois de a aplicação estar pronta, numa thread própria: nem a leitura do banco
 * nem a rodada atrasam a subida. A rodada chama o método do bean do controle, e a trava das tarefas
 * agendadas vale para ela. Quem roda recebe o instante da conclusão que motivou a rodada, para não
 * repetir a de outra instância. A falha sai no log pela classe da exceção.
 *
 * <p>Na parada, {@link #stop} interrompe a rodada e {@link #destroy} espera ela terminar, por até
 * {@link #SHUTDOWN_WAIT}, com o banco ainda aberto: só assim a rodada solta a trava, que ficaria
 * presa até o prazo dela e faria a subida seguinte pular o controle. O contexto para todos os
 * controles antes de destruir o primeiro, e o prazo de cada um conta da parada, de modo que eles
 * não se somam.
 *
 * <p>O agendador não é bean: um {@code TaskScheduler} no contexto tomaria o lugar do agendador das
 * tarefas {@code @Scheduled}.
 */
public final class ControlStartupRun
    implements ApplicationListener<ApplicationReadyEvent>, Lifecycle, DisposableBean {

  static final String THREAD_PREFIX = "okei-control-startup-";

  /** Quanto a parada espera a rodada interrompida terminar. */
  static final Duration SHUTDOWN_WAIT = Duration.ofSeconds(10);

  private static final Logger LOG = LoggerFactory.getLogger(ControlStartupRun.class);

  /** A rodada de um ambiente, pelo bean do controle. */
  @FunctionalInterface
  public interface Round {
    /**
     * @param known instante da conclusão que motivou a rodada, ou nulo sem nenhuma
     */
    void run(String environment, @Nullable Instant known);
  }

  private final ControlRuns runs;
  private final ControlRuns.Control control;
  private final List<String> environments;
  private final Supplier<Duration> interval;
  private final Round round;
  private final Map<String, ScheduledFuture<?>> scheduled = new ConcurrentHashMap<>();
  private @Nullable ThreadPoolTaskScheduler scheduler;
  private long stoppedAt;
  private boolean stopped;

  /**
   * @param interval maior intervalo entre duas rodadas do agendamento normal, pedido uma vez, fora
   *     da thread da subida
   */
  public ControlStartupRun(
      ControlRuns runs,
      ControlRuns.Control control,
      List<String> environments,
      Supplier<Duration> interval,
      Round round) {
    this.runs = Objects.requireNonNull(runs, "runs");
    this.control = Objects.requireNonNull(control, "control");
    this.environments = List.copyOf(environments);
    this.interval = Objects.requireNonNull(interval, "interval");
    this.round = Objects.requireNonNull(round, "round");
  }

  @Override
  public synchronized void onApplicationEvent(ApplicationReadyEvent event) {
    if (scheduler != null || stopped) {
      return;
    }
    ThreadPoolTaskScheduler created = new ThreadPoolTaskScheduler();
    created.setPoolSize(1);
    created.setThreadNamePrefix(THREAD_PREFIX);
    created.setDaemon(true);
    created.initialize();
    scheduler = created;
    created.execute(() -> plan(created));
  }

  private void plan(ThreadPoolTaskScheduler on) {
    Duration every = interval.get();
    for (String environment : environments) {
      Optional<ControlRuns.Conclusion> last = runs.last(control, environment);
      Instant known = last.map(ControlRuns.Conclusion::at).orElse(null);
      Duration delay = remaining(last, every);
      scheduled.put(
          environment,
          on.getScheduledThreadPoolExecutor()
              .schedule(() -> run(environment, known), delay.toNanos(), TimeUnit.NANOSECONDS));
      LOG.info(
          "control startup run: control={} environment={} result={}",
          control.value(),
          environment,
          delay.isZero() ? "now" : "scheduled");
    }
  }

  /** O tempo que falta: zero sem conclusão, com o intervalo vencido ou com o instante no futuro. */
  static Duration remaining(Optional<ControlRuns.Conclusion> last, Duration interval) {
    if (last.isEmpty()) {
      return Duration.ZERO;
    }
    Duration elapsed = last.get().elapsed();
    if (ClockAnomaly.elapsed(elapsed, interval)) {
      return Duration.ZERO;
    }
    return elapsed.isNegative() ? interval : interval.minus(elapsed);
  }

  private void run(String environment, @Nullable Instant known) {
    try {
      round.run(environment, known);
    } catch (RuntimeException e) {
      // Só a classe: a mensagem pode trazer detalhe do banco ou da WORM
      LOG.error(
          "control startup run: control={} environment={} result=failed failure={}",
          control.value(),
          environment,
          e.getClass().getName());
    }
  }

  /**
   * Quanto falta para a primeira rodada do ambiente, ou vazio antes de ela ser agendada. Zero ou
   * negativo quando ela já saiu.
   */
  public Optional<Duration> untilFirstRun(String environment) {
    return Optional.ofNullable(scheduled.get(environment))
        .map(future -> Duration.ofNanos(future.getDelay(TimeUnit.NANOSECONDS)));
  }

  /** A primeira rodada do ambiente já terminou, com ou sem conclusão. */
  public boolean firstRunFinished(String environment) {
    ScheduledFuture<?> future = scheduled.get(environment);
    return future != null && future.isDone();
  }

  /** Quem começa é o {@link ApplicationReadyEvent}, depois de a aplicação estar pronta. */
  @Override
  public void start() {}

  @Override
  public synchronized boolean isRunning() {
    return scheduler != null && !stopped;
  }

  /** Interrompe a rodada em andamento e desiste da que ainda não saiu, sem esperar. */
  @Override
  public synchronized void stop() {
    if (stopped) {
      return;
    }
    stopped = true;
    stoppedAt = System.nanoTime();
    if (scheduler != null) {
      scheduler.shutdown();
    }
  }

  /** Espera a rodada interrompida terminar, antes de o banco fechar. */
  @Override
  public synchronized void destroy() {
    stop();
    if (scheduler == null) {
      return;
    }
    long left = SHUTDOWN_WAIT.toNanos() - (System.nanoTime() - stoppedAt);
    try {
      if (!scheduler
          .getScheduledThreadPoolExecutor()
          .awaitTermination(left, TimeUnit.NANOSECONDS)) {
        LOG.warn("control startup run: control={} result=still_running", control.value());
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  @Override
  public String toString() {
    return "ControlStartupRun";
  }
}
