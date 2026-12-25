package io.github.okeimind.audit.anchor;

import io.github.okeimind.shared.ControlRuns;
import java.time.Instant;
import java.util.Objects;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Agenda da conferência diária no {@code worker}: a cada {@code
 * okei.audit.anchor.conference-interval}, uma conferência por ambiente, com uma execução por vez no
 * cluster (ShedLock). A falha de um ambiente não impede a do outro. A primeira de cada ambiente sai
 * pelo tempo que falta desde a última conclusão gravada, por {@link #conferAtStartup}. A classe não
 * é final porque o ShedLock a envolve num proxy.
 */
public class AnchorConferenceJob {

  static final String LOCK_NAME = "audit-anchor-conference";

  private static final Logger LOG = LoggerFactory.getLogger(AnchorConferenceJob.class);

  private static final String LOCK_AT_MOST_FOR =
      "${okei.audit.anchor.conference-lock-at-most-for:"
          + AnchorProperties.DEFAULT_CONFERENCE_LOCK_AT_MOST_FOR
          + "}";

  private final AnchorConference conference;
  private final ControlRuns runs;

  public AnchorConferenceJob(AnchorConference conference, ControlRuns runs) {
    this.conference = Objects.requireNonNull(conference, "conference");
    this.runs = Objects.requireNonNull(runs, "runs");
  }

  @Scheduled(
      fixedDelayString =
          "${okei.audit.anchor.conference-interval:"
              + AnchorProperties.DEFAULT_CONFERENCE_INTERVAL
              + "}",
      initialDelayString =
          "${okei.audit.anchor.conference-interval:"
              + AnchorProperties.DEFAULT_CONFERENCE_INTERVAL
              + "}")
  @SchedulerLock(name = LOCK_NAME, lockAtMostFor = LOCK_AT_MOST_FOR)
  public void confer() {
    AnchorJob.ENVIRONMENTS.forEach(this::confer);
  }

  /**
   * A primeira conferência do ambiente depois da subida, com a mesma trava da agendada. Se outra
   * instância concluiu depois de {@code known}, a conclusão que motivou esta rodada, não faz nada.
   */
  @SchedulerLock(name = LOCK_NAME, lockAtMostFor = LOCK_AT_MOST_FOR)
  public void conferAtStartup(String environment, @Nullable Instant known) {
    if (!runs.concludedAfter(ControlRuns.Control.ANCHOR_CONFERENCE, environment, known)) {
      confer(environment);
    }
  }

  private void confer(String environment) {
    try {
      conference.run(environment);
    } catch (RuntimeException e) {
      // Só a classe: a mensagem pode trazer detalhe do banco ou da WORM
      LOG.error(
          "anchor conference failed: environment={} failure={}",
          environment,
          e.getClass().getName());
    }
  }
}
