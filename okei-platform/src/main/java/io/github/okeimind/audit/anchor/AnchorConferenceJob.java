package io.github.okeimind.audit.anchor;

import java.util.Objects;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Agenda da conferência diária no {@code worker}: a cada {@code
 * okei.audit.anchor.conference-interval}, uma conferência por ambiente, com uma execução por vez no
 * cluster (ShedLock). A falha de um ambiente não impede a do outro. A classe não é final porque o
 * ShedLock a envolve num proxy.
 */
public class AnchorConferenceJob {

  static final String LOCK_NAME = "audit-anchor-conference";

  private static final Logger LOG = LoggerFactory.getLogger(AnchorConferenceJob.class);

  private final AnchorConference conference;

  public AnchorConferenceJob(AnchorConference conference) {
    this.conference = Objects.requireNonNull(conference, "conference");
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
  @SchedulerLock(
      name = LOCK_NAME,
      lockAtMostFor =
          "${okei.audit.anchor.conference-lock-at-most-for:"
              + AnchorProperties.DEFAULT_CONFERENCE_LOCK_AT_MOST_FOR
              + "}")
  public void confer() {
    for (String environment : AnchorJob.ENVIRONMENTS) {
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
}
