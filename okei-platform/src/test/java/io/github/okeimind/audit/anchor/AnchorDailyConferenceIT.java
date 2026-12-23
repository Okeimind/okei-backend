package io.github.okeimind.audit.anchor;

import static io.github.okeimind.audit.anchor.AnchorRig.PRODUCTION;
import static io.github.okeimind.audit.anchor.AnchorRig.SANDBOX;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.audit.AuditScope;
import io.github.okeimind.audit.anchor.AnchorConference.Alert;
import io.github.okeimind.audit.anchor.AnchorConference.Outcome;
import io.github.okeimind.audit.verify.TestStamps;
import io.github.okeimind.audit.verify.VerifyDatabase;
import io.github.okeimind.shared.WormCompliance;
import io.github.okeimind.shared.adapters.worm.VersionAppendingWorm;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Conferência diária contra a WORM, por ambiente, com o relógio simulado dando o "diário": compara
 * com a WORM os checkpoints gravados desde a conferência anterior e lista as versões de todas as
 * chaves. Um teste por alerta, cada um com o controle que passa. A divergência grava a parada só no
 * ambiente em que ocorreu, e o job da âncora para de gravar nele.
 */
@Testcontainers
class AnchorDailyConferenceIT {

  @Container
  private static final PostgreSQLContainer POSTGRES =
      io.github.okeimind.db.MigratedPostgres.newContainer();

  private static final Duration DAY = Duration.ofDays(1);

  private static AnchorRig rig;

  private VersionAppendingWorm worm;
  private AuditScope a;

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
  void doubleWorm() throws SQLException {
    rig.reset();
    worm = new VersionAppendingWorm();
    rig.worm = worm;
    rig.compliance = new WormCompliance(Duration.ofDays(3650), false);
  }

  /** Dois checkpoints de {@code production} a 5 minutos e um de {@code sandbox}. */
  private void twoCheckpoints() throws SQLException {
    a = rig.envelopeWithEvents(PRODUCTION, 3);
    assertThat(rig.checkpointer().run(PRODUCTION).written().id()).isEqualTo(1);
    rig.append(a, 1);
    rig.db.clock.advance(Duration.ofMinutes(5));
    assertThat(rig.checkpointer().run(PRODUCTION).written().id()).isEqualTo(2);
    rig.envelopeWithEvents(SANDBOX, 1);
    assertThat(rig.checkpointer().run(SANDBOX).written().id()).isEqualTo(1);
  }

  /**
   * Checkpoints de {@code production} até o id dado, a 5 minutos um do outro, pelo job, a partir
   * dos que já existem.
   */
  private void checkpointsThrough(long id) throws SQLException {
    if (rig.ids(PRODUCTION).isEmpty()) {
      twoCheckpoints();
    }
    for (long next = rig.ids(PRODUCTION).getLast() + 1; next <= id; next++) {
      rig.append(a, 1);
      rig.db.clock.advance(Duration.ofMinutes(5));
      assertThat(rig.checkpointer().run(PRODUCTION).written().id()).isEqualTo(next);
    }
  }

  @Test
  void intactTrailRaisesNoAlertAndMarksWhatWasConferred() throws SQLException {
    twoCheckpoints();
    rig.db.clock.advance(DAY);

    AnchorConference conference = rig.conference();
    AnchorConference.Result production = conference.run(PRODUCTION);
    AnchorConference.Result sandbox = conference.run(SANDBOX);

    assertThat(production.outcome()).isEqualTo(Outcome.CONFERRED);
    assertThat(production.alerts()).isEmpty();
    assertThat(production.conferredThrough()).isEqualTo(2);
    assertThat(sandbox.alerts()).isEmpty();
    assertThat(sandbox.conferredThrough()).isEqualTo(1);
    assertThat(rig.halts(PRODUCTION)).isEmpty();
  }

  /**
   * Divergência de conteúdo num checkpoint gravado desde a conferência anterior: {@code
   * anchor_divergence}, parada gravada só em {@code production}, e a rodada seguinte do job para.
   */
  @Test
  void contentDivergenceSinceTheLastConferenceAlertsAndHaltsOnlyThatEnvironment()
      throws SQLException {
    twoCheckpoints();
    AnchorConference conference = rig.conference();
    rig.db.clock.advance(DAY);
    assertThat(conference.run(PRODUCTION).alerts()).isEmpty();
    rig.append(a, 1);
    rig.db.clock.advance(Duration.ofMinutes(5));
    assertThat(rig.checkpointer().run(PRODUCTION).written().id()).isEqualTo(3);
    restampRow(3);
    rig.db.clock.advance(DAY);

    AnchorConference.Result result = conference.run(PRODUCTION);

    // Sem batimento durante o dia, o 3 também vem depois de uma lacuna
    assertThat(result.alerts())
        .containsExactly(
            new Alert(AnchorAlert.DIVERGENCE, 3, HaltReason.CHECKPOINT_DIFFERS.value()),
            new Alert(AnchorAlert.GAP, 3, "none"));
    assertThat(result.conferredThrough()).isEqualTo(3);
    assertThat(rig.halts(PRODUCTION)).containsExactly("checkpoint_differs 3");
    assertThat(rig.halts(SANDBOX)).isEmpty();
    rig.append(a, 1);
    rig.db.clock.advance(Duration.ofMinutes(5));
    assertThat(rig.checkpointer().run(PRODUCTION).outcome()).isEqualTo(Checkpointer.Outcome.HALTED);
    rig.envelopeWithEvents(SANDBOX, 1);
    assertThat(rig.checkpointer().run(SANDBOX).outcome()).isEqualTo(Checkpointer.Outcome.WRITTEN);
  }

  /** A primeira conferência depois da subida compara todos os checkpoints do ambiente. */
  @Test
  void theFirstConferenceComparesEveryCheckpoint() throws SQLException {
    twoCheckpoints();
    restampRow(1);
    rig.db.clock.advance(DAY);

    AnchorConference.Result result = rig.conference().run(PRODUCTION);

    assertThat(result.alerts())
        .containsExactly(
            new Alert(AnchorAlert.DIVERGENCE, 1, HaltReason.CHECKPOINT_DIFFERS.value()));
  }

  @Test
  void rowWithoutItsKeyIsADivergence() throws SQLException {
    twoCheckpoints();
    SwitchableWorm dropping = new SwitchableWorm(worm);
    dropping.dropWrites = true;
    rig.worm = dropping;
    rig.append(a, 1);
    rig.db.clock.advance(Duration.ofMinutes(5));
    assertThat(rig.checkpointer().run(PRODUCTION).written().id()).isEqualTo(3);
    rig.worm = worm;
    rig.db.clock.advance(DAY);

    AnchorConference.Result result = rig.conference().run(PRODUCTION);

    assertThat(result.alerts())
        .containsExactly(new Alert(AnchorAlert.DIVERGENCE, 3, HaltReason.DATABASE_AHEAD.value()));
    assertThat(rig.halts(PRODUCTION)).containsExactly("database_ahead 3");
  }

  /**
   * Segunda versão de uma chave, mesmo de checkpoint já conferido: {@code anchor_extra_version}.
   */
  @Test
  void secondVersionOfAnyKeyAlertsExtraVersion() throws SQLException {
    twoCheckpoints();
    AnchorConference conference = rig.conference();
    rig.db.clock.advance(DAY);
    assertThat(conference.run(PRODUCTION).alerts()).isEmpty();
    worm.appendVersion(CheckpointWorm.key(PRODUCTION, 1), new byte[] {'{', '}'});
    rig.db.clock.advance(DAY);

    AnchorConference.Result result = conference.run(PRODUCTION);

    assertThat(result.alerts())
        .containsExactly(new Alert(AnchorAlert.EXTRA_VERSION, 1, HaltReason.EXTRA_VERSION.value()));
    assertThat(conference.run(SANDBOX).alerts()).isEmpty();
  }

  /**
   * Intervalo entre {@code genTime} consecutivos: exatamente 1 h 15 min passa; 1 s a mais gera
   * {@code anchor_gap}. Com o relógio em segundo inteiro, em {@code .500} e em microssegundos.
   */
  @ParameterizedTest
  @ValueSource(
      strings = {"2026-12-19T10:00:00Z", "2026-12-19T10:00:00.500Z", "2026-12-19T10:00:00.123456Z"})
  void gapAboveOneHourAndAQuarterBetweenConsecutiveGenTimesAlerts(String start)
      throws SQLException {
    rig.db.clock.set(Instant.parse(start));
    a = rig.envelopeWithEvents(PRODUCTION, 1);
    assertThat(rig.checkpointer().run(PRODUCTION).written().id()).isEqualTo(1);
    rig.db.clock.advance(Duration.ofMinutes(75));
    rig.append(a, 1);
    assertThat(rig.checkpointer().run(PRODUCTION).written().id()).isEqualTo(2);
    rig.db.clock.advance(Duration.ofMinutes(75).plusSeconds(1));
    rig.append(a, 1);
    assertThat(rig.checkpointer().run(PRODUCTION).written().id()).isEqualTo(3);
    rig.db.clock.advance(DAY);

    AnchorConference.Result result = rig.conference().run(PRODUCTION);

    assertThat(result.alerts()).containsExactly(new Alert(AnchorAlert.GAP, 3, "none"));
    assertThat(rig.halts(PRODUCTION)).isEmpty();
  }

  @Test
  void wormOutOfServiceConfersNothingAndKeepsTheMark() throws SQLException {
    twoCheckpoints();
    AnchorConference conference = rig.conference();
    SwitchableWorm failing = new SwitchableWorm(worm);
    failing.failReads = true;
    rig.worm = failing;
    AnchorConference down = rig.conference();

    assertThat(down.run(PRODUCTION).outcome()).isEqualTo(Outcome.WORM_UNAVAILABLE);
    rig.worm = worm;
    assertThat(conference.run(PRODUCTION).conferredThrough()).isEqualTo(2);
  }

  /**
   * A parada pendente de outro id, de outro motivo ou de outro ambiente não dispensa a nova; a
   * igual dispensa, também para outra instância.
   */
  @Test
  void aPendingHaltOfAnotherIdReasonOrEnvironmentDoesNotReplaceTheNewOne() throws SQLException {
    checkpointsThrough(4);
    JdbcAnchorStore store = new JdbcAnchorStore(rig.worker);
    Instant at = rig.db.clock.instant();
    store.halt(PRODUCTION, HaltReason.CHECKPOINT_DIFFERS, 2, at);
    store.halt(PRODUCTION, HaltReason.DATABASE_AHEAD, 3, at.plusSeconds(1));
    store.halt(SANDBOX, HaltReason.CHECKPOINT_DIFFERS, 3, at);
    rig.db.clock.advance(Duration.ofMinutes(1));
    restampRow(3);

    for (int instance = 0; instance < 2; instance++) {
      assertThat(rig.conference().run(PRODUCTION).alerts()).hasSize(1);
    }

    assertThat(rig.halts(PRODUCTION))
        .containsExactly("checkpoint_differs 2", "database_ahead 3", "checkpoint_differs 3");
    assertThat(rig.halts(SANDBOX)).containsExactly("checkpoint_differs 3");
  }

  @Test
  void theScheduleIsDailyByDefault() {
    assertThat(Duration.parse(AnchorProperties.DEFAULT_CONFERENCE_INTERVAL)).isEqualTo(DAY);
    assertThat(AnchorConferenceJob.LOCK_NAME).isEqualTo("audit-anchor-conference");
  }

  /** Troca o carimbo da linha por outro da mesma TSA, como o atacante com o banco. */
  private static void restampRow(long id) throws SQLException {
    StoredCheckpoint row = rig.row(PRODUCTION, id).orElseThrow();
    byte[] token =
        TestStamps.of(AnchorTestPki.get().production).stamp(row.checkpointHash(), row.tsaGenTime());
    rig.db.attack(admin ->
        VerifyDatabase.exec(
            admin,
            "UPDATE public.audit_checkpoint SET tsa_token = ? WHERE environment = ? AND id = ?",
            token,
            PRODUCTION,
            id));
    assertThat(rig.row(PRODUCTION, id).orElseThrow().tsaToken()).isNotEqualTo(row.tsaToken());
  }
}
