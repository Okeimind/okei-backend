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
import io.github.okeimind.shared.WormLockMode;
import io.github.okeimind.shared.WormRetention;
import io.github.okeimind.shared.adapters.worm.VersionAppendingWorm;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Conferência diária contra a WORM, por ambiente, com o relógio simulado dando o "diário": compara
 * com a WORM os checkpoints gravados desde a conferência anterior e lista as versões de todas as
 * chaves. Um teste por alerta, cada um com o controle que passa. A divergência grava a parada só no
 * ambiente em que ocorreu, e o job da âncora para de gravar nele; a marca da conferência fica antes
 * dela até a correção.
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
    assertThat(result.conferredThrough()).isEqualTo(2);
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

  // A marca e a divergência de conteúdo

  /** Controle dos casos da linha falsa: sem ela, o checkpoint 5 íntegro leva a marca a 5. */
  @Test
  void intactCheckpointMovesTheMark() throws SQLException {
    checkpointsThrough(4);
    AnchorConference conference = rig.conference();
    assertThat(conference.run(PRODUCTION).conferredThrough()).isEqualTo(4);
    checkpointsThrough(5);

    AnchorConference.Result result = conference.run(PRODUCTION);

    assertThat(result.alerts()).isEmpty();
    assertThat(result.conferredThrough()).isEqualTo(5);
    assertThat(rig.halts(PRODUCTION)).isEmpty();
  }

  /**
   * O administrador do banco insere uma linha com id alto, sem chave na WORM: alerta e parada só em
   * {@code production}, e a marca fica no último id íntegro.
   */
  @Test
  void markStopsBeforeARowWithAHighIdAndNoKey() throws SQLException {
    checkpointsThrough(4);
    AnchorConference conference = rig.conference();
    assertThat(conference.run(PRODUCTION).conferredThrough()).isEqualTo(4);
    insertCopyOfTheFourthRow(1000);

    AnchorConference.Result result = conference.run(PRODUCTION);

    assertThat(result.alerts())
        .containsExactly(
            new Alert(AnchorAlert.DIVERGENCE, 1000, HaltReason.DATABASE_AHEAD.value()));
    assertThat(result.conferredThrough()).isEqualTo(4);
    assertThat(rig.halts(PRODUCTION)).containsExactly("database_ahead 1000");
    assertThat(rig.halts(SANDBOX)).isEmpty();
  }

  /**
   * Com a linha falsa apagada e a parada reconhecida, a mesma instância confere o checkpoint 5 que
   * o job gravou depois: o carimbo trocado, da mesma TSA e três minutos depois, é divergência. Sem
   * a troca, a marca vai a 5 sem alerta.
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void afterTheAcknowledgementTheSameInstanceConfersWhatWasWrittenLater(boolean restamped)
      throws SQLException {
    checkpointsThrough(4);
    AnchorConference conference = rig.conference();
    assertThat(conference.run(PRODUCTION).conferredThrough()).isEqualTo(4);
    insertCopyOfTheFourthRow(1000);
    assertThat(conference.run(PRODUCTION).alerts()).hasSize(1);
    rig.deleteCheckpoint(PRODUCTION, 1000);
    rig.acknowledge(PRODUCTION);
    checkpointsThrough(5);
    if (restamped) {
      restampRow(5, Duration.ofMinutes(3));
    }

    AnchorConference.Result same = conference.run(PRODUCTION);
    AnchorConference.Result restarted = rig.conference().run(PRODUCTION);

    if (restamped) {
      Alert differs = new Alert(AnchorAlert.DIVERGENCE, 5, HaltReason.CHECKPOINT_DIFFERS.value());
      assertThat(same.alerts()).containsExactly(differs);
      assertThat(same.conferredThrough()).isEqualTo(4);
      assertThat(restarted.alerts()).containsExactly(differs);
      assertThat(rig.halts(PRODUCTION))
          .containsExactly("database_ahead 1000", "checkpoint_differs 5");
    } else {
      assertThat(same.alerts()).isEmpty();
      assertThat(same.conferredThrough()).isEqualTo(5);
      assertThat(restarted.alerts()).isEmpty();
      assertThat(rig.halts(PRODUCTION)).containsExactly("database_ahead 1000");
    }
  }

  /**
   * Carimbo da linha 3 trocado, com ids íntegros antes e depois. Outra instância já tinha conferido
   * até o 5, e a primeira conferência depois do reinício compara tudo. Sem a troca, a marca vai a 7
   * sem alerta.
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void anInstanceThatStartsOverStopsTheMarkBeforeTheFirstDivergence(boolean restamped)
      throws SQLException {
    checkpointsThrough(5);
    assertThat(rig.conference().run(PRODUCTION).conferredThrough()).isEqualTo(5);
    byte[] original = restamped ? restampRow(3) : null;
    checkpointsThrough(7);

    assertMarkHeldUntilTheRowIsCorrected(rig.conference(), original);
  }

  /**
   * O mesmo na instância que conferiu até o 2: o 3 está no meio do que foi gravado desde então, e o
   * começo não é relido.
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void theSameInstanceStopsTheMarkInTheMiddleOfTheNewCheckpoints(boolean restamped)
      throws SQLException {
    checkpointsThrough(2);
    AnchorConference conference = rig.conference();
    assertThat(conference.run(PRODUCTION).conferredThrough()).isEqualTo(2);
    checkpointsThrough(7);
    byte[] original = restamped ? restampRow(3) : null;

    assertMarkHeldUntilTheRowIsCorrected(conference, original);
  }

  /**
   * Com o carimbo do 3 trocado, a marca fica em 2 em duas conferências e vai a 7 depois da correção
   * e do reconhecimento. Sem carimbo original a devolver, a linha está íntegra: 7, sem alerta.
   */
  private static void assertMarkHeldUntilTheRowIsCorrected(
      AnchorConference conference, byte @Nullable [] original) throws SQLException {
    if (original != null) {
      for (int day = 0; day < 2; day++) {
        AnchorConference.Result held = conference.run(PRODUCTION);
        assertThat(held.alerts())
            .containsExactly(
                new Alert(AnchorAlert.DIVERGENCE, 3, HaltReason.CHECKPOINT_DIFFERS.value()));
        assertThat(held.conferredThrough()).isEqualTo(2);
        rig.db.clock.advance(DAY);
      }
      token(3, original);
      rig.acknowledge(PRODUCTION);
    }
    AnchorConference.Result released = conference.run(PRODUCTION);
    assertThat(released.alerts()).isEmpty();
    assertThat(released.conferredThrough()).isEqualTo(7);
  }

  /**
   * A mesma divergência em conferências seguidas deixa uma parada só; reconhecida sem a correção da
   * linha, a conferência seguinte grava outra; corrigida e reconhecida, nenhuma.
   */
  @Test
  void repeatedDivergenceKeepsOnePendingHaltAndANewOneOnlyAfterTheAcknowledgement()
      throws SQLException {
    checkpointsThrough(2);
    AnchorConference conference = rig.conference();
    assertThat(conference.run(PRODUCTION).conferredThrough()).isEqualTo(2);
    checkpointsThrough(7);
    byte[] original = restampRow(3);

    assertThat(conference.run(PRODUCTION).alerts()).hasSize(1);
    rig.db.clock.advance(DAY);
    assertThat(conference.run(PRODUCTION).alerts()).hasSize(1);
    assertThat(rig.halts(PRODUCTION)).containsExactly("checkpoint_differs 3");

    rig.acknowledge(PRODUCTION);
    rig.db.clock.advance(DAY);
    assertThat(conference.run(PRODUCTION).alerts()).hasSize(1);
    rig.db.clock.advance(DAY);
    assertThat(conference.run(PRODUCTION).alerts()).hasSize(1);
    assertThat(rig.halts(PRODUCTION))
        .containsExactly("checkpoint_differs 3", "checkpoint_differs 3");

    token(3, original);
    rig.acknowledge(PRODUCTION);
    rig.db.clock.advance(DAY);
    assertThat(conference.run(PRODUCTION).alerts()).isEmpty();
    assertThat(rig.halts(PRODUCTION)).hasSize(2);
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

  /**
   * A segunda versão só alerta: não grava parada e não segura a marca, nem na instância que já
   * conferiu o id nem na que o confere pela primeira vez.
   */
  @Test
  void secondVersionDoesNotHoldTheMark() throws SQLException {
    checkpointsThrough(4);
    AnchorConference conference = rig.conference();
    assertThat(conference.run(PRODUCTION).conferredThrough()).isEqualTo(4);
    worm.appendVersion(CheckpointWorm.key(PRODUCTION, 2), new byte[] {'{', '}'});

    assertOnlyAlerts(
        conference, new Alert(AnchorAlert.EXTRA_VERSION, 2, HaltReason.EXTRA_VERSION.value()));
  }

  /** A versão em modo governance só alerta, sem parada, e também não segura a marca. */
  @Test
  void versionInGovernanceModeDoesNotHoldTheMark() throws SQLException {
    checkpointsThrough(4);
    AnchorConference conference = rig.conference();
    assertThat(conference.run(PRODUCTION).conferredThrough()).isEqualTo(4);
    worm.retention(
        CheckpointWorm.key(PRODUCTION, 3),
        "1",
        new WormRetention(WormLockMode.GOVERNANCE, VersionAppendingWorm.RETAIN_UNTIL));

    assertOnlyAlerts(
        conference, new Alert(AnchorAlert.DIVERGENCE, 3, AnchorConference.NOT_COMPLIANT));
  }

  /** Nem a retenção menor que o prazo, conferida só nos checkpoints depois da marca. */
  @Test
  void versionWithAShortRetentionDoesNotHoldTheMark() throws SQLException {
    checkpointsThrough(4);
    worm.retention(
        CheckpointWorm.key(PRODUCTION, 3),
        "1",
        new WormRetention(WormLockMode.COMPLIANCE, rig.db.clock.instant().plus(DAY)));

    assertOnlyAlerts(
        rig.conference(), new Alert(AnchorAlert.DIVERGENCE, 3, AnchorConference.NOT_COMPLIANT));
  }

  /** O alerta sai, sem parada, e a marca fica em 4 na mesma instância e numa nova. */
  private static void assertOnlyAlerts(AnchorConference conference, Alert alert)
      throws SQLException {
    for (AnchorConference each : List.of(conference, rig.conference())) {
      AnchorConference.Result result = each.run(PRODUCTION);
      assertThat(result.alerts()).containsExactly(alert);
      assertThat(result.conferredThrough()).isEqualTo(4);
    }
    assertThat(rig.halts(PRODUCTION)).isEmpty();
  }

  /**
   * O checkpoint com divergência entra na conta da lacuna: 1 h 15 min exatos entre o {@code
   * genTime} dele e o do seguinte passam, e 1 s a mais gera {@code anchor_gap} no seguinte. O
   * anterior a ele está 5 minutos antes.
   */
  @ParameterizedTest
  @CsvSource({
    "2026-12-19T10:00:00Z, 0",
    "2026-12-19T10:00:00Z, 1",
    "2026-12-19T10:00:00.500Z, 0",
    "2026-12-19T10:00:00.500Z, 1",
    "2026-12-19T10:00:00.123456Z, 0",
    "2026-12-19T10:00:00.123456Z, 1"
  })
  void gapIsMeasuredFromTheCheckpointWithTheDivergence(String start, long secondsOverTheLimit)
      throws SQLException {
    rig.db.clock.set(Instant.parse(start));
    checkpointsThrough(2);
    rig.append(a, 1);
    rig.db.clock.advance(Duration.ofMinutes(75).plusSeconds(secondsOverTheLimit));
    assertThat(rig.checkpointer().run(PRODUCTION).written().id()).isEqualTo(3);
    restampRow(2);

    AnchorConference.Result result = rig.conference().run(PRODUCTION);

    Alert differs = new Alert(AnchorAlert.DIVERGENCE, 2, HaltReason.CHECKPOINT_DIFFERS.value());
    if (secondsOverTheLimit == 0) {
      assertThat(result.alerts()).containsExactly(differs);
    } else {
      assertThat(result.alerts()).containsExactly(differs, new Alert(AnchorAlert.GAP, 3, "none"));
    }
    assertThat(result.conferredThrough()).isEqualTo(1);
  }

  /**
   * A WORM responde a listagem e falha só na leitura do objeto do 6, que tem o carimbo trocado: a
   * conferência termina sem a WORM e a marca não anda. Com a WORM de volta, a mesma instância
   * alerta no 6 e a marca para no 5.
   */
  @Test
  void failureReadingTheObjectOfOneIdKeepsTheMarkBeforeIt() throws SQLException {
    SwitchableWorm failing = new SwitchableWorm(worm);
    rig.worm = failing;
    checkpointsThrough(4);
    AnchorConference conference = rig.conference();
    assertThat(conference.run(PRODUCTION).conferredThrough()).isEqualTo(4);
    checkpointsThrough(7);
    restampRow(6);
    failing.failObjectReadOf = CheckpointWorm.key(PRODUCTION, 6);

    AnchorConference.Result down = conference.run(PRODUCTION);

    assertThat(down.outcome()).isEqualTo(Outcome.WORM_UNAVAILABLE);
    assertThat(down.conferredThrough()).isEqualTo(4);
    assertThat(rig.halts(PRODUCTION)).isEmpty();

    failing.healKeys();
    AnchorConference.Result back = conference.run(PRODUCTION);
    assertThat(back.outcome()).isEqualTo(Outcome.CONFERRED);
    assertThat(back.alerts())
        .containsExactly(
            new Alert(AnchorAlert.DIVERGENCE, 6, HaltReason.CHECKPOINT_DIFFERS.value()));
    assertThat(back.conferredThrough()).isEqualTo(5);
  }

  /**
   * O mesmo com a consulta de retenção: a da listagem das chaves responde, e a do 6, na comparação,
   * falha. Com a WORM de volta, a retenção curta do 6 aparece.
   */
  @Test
  void failureReadingTheRetentionOfOneIdKeepsTheMark() throws SQLException {
    SwitchableWorm failing = new SwitchableWorm(worm);
    rig.worm = failing;
    checkpointsThrough(4);
    AnchorConference conference = rig.conference();
    assertThat(conference.run(PRODUCTION).conferredThrough()).isEqualTo(4);
    checkpointsThrough(7);
    String sixth = CheckpointWorm.key(PRODUCTION, 6);
    worm.retention(
        sixth, "1", new WormRetention(WormLockMode.COMPLIANCE, rig.db.clock.instant().plus(DAY)));
    failing.failRetentionOf(sixth, 1);

    AnchorConference.Result down = conference.run(PRODUCTION);

    assertThat(down.outcome()).isEqualTo(Outcome.WORM_UNAVAILABLE);
    assertThat(down.conferredThrough()).isEqualTo(4);

    failing.healKeys();
    AnchorConference.Result back = conference.run(PRODUCTION);
    assertThat(back.alerts())
        .containsExactly(new Alert(AnchorAlert.DIVERGENCE, 6, AnchorConference.NOT_COMPLIANT));
    assertThat(back.conferredThrough()).isEqualTo(7);
  }

  @Test
  void theScheduleIsDailyByDefault() {
    assertThat(Duration.parse(AnchorProperties.DEFAULT_CONFERENCE_INTERVAL)).isEqualTo(DAY);
    assertThat(AnchorConferenceJob.LOCK_NAME).isEqualTo("audit-anchor-conference");
  }

  /** Troca o carimbo da linha por outro da mesma TSA e devolve o original. */
  private static byte[] restampRow(long id) throws SQLException {
    return restampRow(id, Duration.ZERO);
  }

  /** O mesmo, com o carimbo novo pedido {@code later} depois do original. */
  private static byte[] restampRow(long id, Duration later) throws SQLException {
    StoredCheckpoint row = rig.row(PRODUCTION, id).orElseThrow();
    token(
        id,
        TestStamps.of(AnchorTestPki.get().production)
            .stamp(row.checkpointHash(), row.tsaGenTime().plus(later)));
    assertThat(rig.row(PRODUCTION, id).orElseThrow().tsaToken()).isNotEqualTo(row.tsaToken());
    return row.tsaToken();
  }

  /** Grava o carimbo na linha, como o atacante com o banco. */
  private static void token(long id, byte[] token) throws SQLException {
    rig.db.attack(admin ->
        VerifyDatabase.exec(
            admin,
            "UPDATE public.audit_checkpoint SET tsa_token = ? WHERE environment = ? AND id = ?",
            token,
            PRODUCTION,
            id));
  }

  /**
   * Copia a linha do checkpoint 4 para outro id, como o atacante com o banco, sem tocar na WORM.
   */
  private static void insertCopyOfTheFourthRow(long id) throws SQLException {
    rig.db.attack(admin -> {
      VerifyDatabase.exec(
          admin,
          "CREATE TEMP TABLE forged ON COMMIT DROP AS SELECT * FROM public.audit_checkpoint"
              + " WHERE environment = ? AND id = 4",
          PRODUCTION);
      VerifyDatabase.exec(admin, "UPDATE forged SET id = ?", id);
      VerifyDatabase.exec(admin, "INSERT INTO public.audit_checkpoint SELECT * FROM forged");
      return null;
    });
    assertThat(rig.ids(PRODUCTION)).endsWith(id);
  }
}
