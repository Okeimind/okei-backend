package io.github.okeimind.audit;

import static io.github.okeimind.audit.anchor.AnchorRig.PRODUCTION;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.audit.anchor.AnchorAlert;
import io.github.okeimind.audit.anchor.AnchorConference;
import io.github.okeimind.audit.anchor.AnchorRig;
import io.github.okeimind.audit.verify.EventStatus;
import io.github.okeimind.audit.verify.TrailSource.Event;
import io.github.okeimind.audit.verify.VerificationReport;
import io.github.okeimind.db.MigratedPostgres;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.Parameter;
import org.junit.jupiter.params.ParameterizedClass;
import org.junit.jupiter.params.provider.ValueSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Limites aceitos da âncora, como testes que mostram o caso passando. Estão declarados em {@code
 * docs/dev/audit.md}, seção "Limites da prova".
 */
@Testcontainers
@ParameterizedClass(name = "relógio em {0}")
@ValueSource(
    strings = {"2026-12-19T10:00:00Z", "2026-12-19T10:00:00.500Z", "2026-12-19T10:00:00.123456Z"})
class AuditProofLimitsIT {

  @Container private static final PostgreSQLContainer POSTGRES = MigratedPostgres.newContainer();

  private static AnchorRig rig;

  @Parameter String start;

  private AuditScope scope;

  @BeforeAll
  static void start() throws SQLException {
    rig = AnchorRig.start(POSTGRES);
  }

  @AfterAll
  static void stop() {
    if (rig != null) {
      rig.close();
    }
  }

  @BeforeEach
  void oneAnchoredTrail() throws SQLException {
    rig.reset();
    rig.db.clock.set(Instant.parse(start));
    scope = rig.envelopeWithEvents(PRODUCTION, 3);
    assertThat(rig.checkpointer().run(PRODUCTION).written().id()).isEqualTo(1);
    assertThat(rig.verifyWithWorm(PRODUCTION).passed()).as("controle").isTrue();
  }

  /**
   * Evento inventado depois do último checkpoint, com a cadeia recalculada: a verificação completa
   * passa, com o evento ainda sem âncora, e o checkpoint seguinte o ancora como qualquer outro. A
   * âncora prova que a trilha não mudou depois do carimbo, e não que o evento aconteceu.
   */
  @Test
  void anInventedEventAfterTheLastCheckpointIsAnchoredByTheNext() throws SQLException {
    List<Event> events = rig.db.events(PRODUCTION, scope);
    Event last = events.getLast();
    rig.db.rewrite(PRODUCTION, scope, List.of(events.get(0), events.get(1), last, last));

    VerificationReport inTheWindow = rig.verifyWithWorm(PRODUCTION);
    assertThat(inTheWindow.passed()).isTrue();
    assertThat(inTheWindow.scope(scope).orElseThrow().statusOf(4))
        .isEqualTo(EventStatus.UNANCHORED);

    rig.db.clock.advance(Duration.ofMinutes(5));
    assertThat(rig.checkpointer().run(PRODUCTION).written().id()).isEqualTo(2);

    VerificationReport anchored = rig.verifyWithWorm(PRODUCTION);
    assertThat(anchored.passed()).isTrue();
    assertThat(anchored.scope(scope).orElseThrow().statusOf(4)).isEqualTo(EventStatus.APPROVED);
  }

  /**
   * Quem para o {@code worker} não é impedido. Os eventos do período ficam sem âncora, a volta
   * deixa uma lacuna entre os carimbos, e a conferência avisa com {@code anchor_gap}. A verificação
   * completa mostra a lacuna e passa.
   */
  @Test
  void aStoppedWorkerLeavesAGapAndAnAlertAndIsNotPrevented() throws SQLException {
    rig.append(scope, 2);
    rig.db.clock.advance(Duration.ofHours(6));
    VerificationReport stopped = rig.verifyWithWorm(PRODUCTION);
    assertThat(stopped.scope(scope).orElseThrow().statusOf(5)).isEqualTo(EventStatus.UNANCHORED);
    assertThat(rig.conference().run(PRODUCTION).alerts())
        .as("enquanto não volta, a conferência não vê carimbo novo para comparar")
        .isEmpty();

    assertThat(rig.checkpointer().run(PRODUCTION).written().id()).isEqualTo(2);

    assertThat(rig.conference().run(PRODUCTION).alerts())
        .containsExactly(new AnchorConference.Alert(AnchorAlert.GAP, 2, "none"));
    assertThat(rig.halts(PRODUCTION)).isEmpty();
    VerificationReport resumed = rig.verifyWithWorm(PRODUCTION);
    assertThat(resumed.passed()).isTrue();
    assertThat(resumed.gaps()).hasSize(1);
  }
}
