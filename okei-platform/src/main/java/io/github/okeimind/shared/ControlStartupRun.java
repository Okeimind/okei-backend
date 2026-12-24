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
 * <p>O agendador não é bean: um {@code TaskScheduler} no contexto tomaria o lugar do agendador das
 * tarefas {@code @Scheduled}.
 */
public final class ControlStartupRun
    implements ApplicationListener<ApplicationReadyEvent>, DisposableBean {

  static final String THREAD_PREFIX = "okei-control-startup-";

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
    if (scheduler != null) {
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

  @Override
  public synchronized void destroy() {
    if (scheduler != null) {
      scheduler.shutdown();
    }
  }

  @Override
  public String toString() {
    return "ControlStartupRun";
  }
}
