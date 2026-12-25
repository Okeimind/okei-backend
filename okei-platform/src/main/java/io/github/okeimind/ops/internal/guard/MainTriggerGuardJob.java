package io.github.okeimind.ops.internal.guard;

import io.github.okeimind.shared.LastSuccessGauge;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import java.sql.SQLException;
import java.time.Clock;
import java.util.List;
import java.util.Objects;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * A conferência dos gatilhos do banco principal no {@code worker}: na subida e depois a cada {@code
 * okei.main-trigger-guard.interval}, uma instância por vez no cluster (ShedLock). Sem espera
 * inicial, a primeira sai com o agendador, e o {@code worker} que reinicia antes do intervalo
 * também confere. Cada instância conta o próprio intervalo, e por isso cada uma atualiza as
 * próprias métricas.
 *
 * <p>A rodada em que alguma consulta falha conta uma vez na métrica e sai no log pela classe da
 * primeira exceção; os desvios que as outras acharam já saíram, e a rodada seguinte tenta de novo.
 * A classe não é final porque o ShedLock a envolve num proxy.
 */
public class MainTriggerGuardJob {

  /** Intervalo entre duas conferências, com piso e teto conferidos na subida. */
  static final String INTERVAL = "okei.main-trigger-guard.interval";

  static final String DEFAULT_INTERVAL = "PT24H";
  static final String LOCK_NAME = "main-trigger-guard";

  /** Folga larga sobre as quatro consultas, cada uma com a espera da própria conexão. */
  static final String LOCK_AT_MOST_FOR = "PT10M";

  /** Conferências que não chegaram ao fim. */
  public static final String FAILURES = "okei.main.trigger.guard.failures";

  /** Instante da última conferência concluída, com ou sem achado. */
  public static final String LAST_SUCCESS = "okei.main.trigger.guard.last.success";

  private static final Logger LOG = LoggerFactory.getLogger(MainTriggerGuardJob.class);

  private final MainTriggerGuard guard;
  private final Clock clock;
  private final Counter failures;
  private final LastSuccessGauge lastSuccess;

  public MainTriggerGuardJob(MainTriggerGuard guard, Clock clock, MeterRegistry registry) {
    this.guard = Objects.requireNonNull(guard, "guard");
    this.clock = Objects.requireNonNull(clock, "clock");
    this.failures =
        Counter.builder(FAILURES)
            .description("Checks of the main database triggers that did not finish")
            .register(registry);
    this.lastSuccess =
        new LastSuccessGauge(
            registry,
            clock,
            LAST_SUCCESS,
            "Last finished check of the main database triggers",
            Tags.empty());
  }

  @Scheduled(fixedDelayString = "${" + INTERVAL + ":" + DEFAULT_INTERVAL + "}")
  @SchedulerLock(name = LOCK_NAME, lockAtMostFor = LOCK_AT_MOST_FOR)
  public void verify() {
    try {
      List<MainTriggerGuard.Finding> findings = guard.verify();
      lastSuccess.concluded(clock.instant());
      LOG.info("main trigger guard: findings={}", findings.size());
    } catch (SQLException | RuntimeException e) {
      failures.increment();
      // Só a classe: a mensagem do banco pode trazer nome de objeto
      LOG.error("main trigger guard failed: failure={}", e.getClass().getName());
    }
  }
}
