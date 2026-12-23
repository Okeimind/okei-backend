package io.github.okeimind.audit.anchor;

import java.util.List;
import java.util.Objects;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Agenda do checkpoint no {@code worker}: a cada {@code okei.audit.anchor.interval}, uma rodada por
 * ambiente, com uma execução por vez no cluster (ShedLock). A parada ou a falha de um ambiente não
 * impede a rodada do outro. O job não passa pela fila de jobs. A classe não é final porque o
 * ShedLock a envolve num proxy.
 */
public class AnchorJob {

  static final String LOCK_NAME = "audit-anchor";
  static final List<String> ENVIRONMENTS = List.of("production", "sandbox");

  private static final Logger LOG = LoggerFactory.getLogger(AnchorJob.class);

  private final Checkpointer checkpointer;

  public AnchorJob(Checkpointer checkpointer) {
    this.checkpointer = Objects.requireNonNull(checkpointer, "checkpointer");
  }

  @Scheduled(
      fixedDelayString = "${okei.audit.anchor.interval:" + AnchorProperties.DEFAULT_INTERVAL + "}",
      initialDelayString =
          "${okei.audit.anchor.interval:" + AnchorProperties.DEFAULT_INTERVAL + "}")
  @SchedulerLock(
      name = LOCK_NAME,
      lockAtMostFor =
          "${okei.audit.anchor.lock-at-most-for:" + AnchorProperties.DEFAULT_LOCK_AT_MOST_FOR + "}")
  public void checkpoint() {
    for (String environment : ENVIRONMENTS) {
      try {
        checkpointer.run(environment);
      } catch (RuntimeException e) {
        // Só a classe: a mensagem pode trazer detalhe do banco ou da WORM
        LOG.error(
            "anchor round failed: environment={} failure={}", environment, e.getClass().getName());
      }
    }
  }
}
