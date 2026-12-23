package io.github.okeimind.audit.anchor;

import static io.github.okeimind.audit.anchor.AnchorRig.PRODUCTION;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.audit.AuditScope;
import io.github.okeimind.audit.anchor.Checkpointer.Alerted;
import io.github.okeimind.audit.anchor.Checkpointer.Outcome;
import io.github.okeimind.audit.anchor.Checkpointer.Restored;
import io.github.okeimind.audit.anchor.Checkpointer.Round;
import io.github.okeimind.audit.anchor.Checkpointer.Written;
import io.github.okeimind.audit.verify.Finding;
import io.github.okeimind.audit.verify.Reason;
import io.github.okeimind.audit.verify.ScopeResult;
import io.github.okeimind.audit.verify.TrailSource.Event;
import io.github.okeimind.audit.verify.VerificationReport;
import io.github.okeimind.audit.verify.VerifyDatabase;
import io.github.okeimind.shared.WormObjectExistsException;
import io.github.okeimind.shared.adapters.worm.VersionAppendingWorm;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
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
 * O anterior vem da WORM: antes de montar o próximo checkpoint, o job lê a última chave de {@code
 * checkpoints/{ambiente}/}, compara com o último do banco e age pela tabela, um caso por teste. O
 * atacante é o administrador do banco, que nunca chama a WORM. Também os dois limites da
 * conferência feita pelo job depois de regravar: ela é parcial, e quem reprova é o verificador da
 * cadeia.
 *
 * <p>Base de cada teste: os envelopes {@code a} e {@code b} com eventos; o checkpoint 1 cobre os
 * dois, e o 2 cobre só {@code a}, que ganhou eventos depois do 1.
 */
@Testcontainers
class AnchorWormRestoreIT {

  @Container
  private static final PostgreSQLContainer POSTGRES =
      io.github.okeimind.db.MigratedPostgres.newContainer();

  private static AnchorRig rig;

  private AuditScope a;
  private AuditScope b;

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
  void twoCheckpoints() throws SQLException {
    rig.reset();
    a = rig.envelopeWithEvents(PRODUCTION, 3);
    b = rig.envelopeWithEvents(PRODUCTION, 2);
    assertThat(rig.checkpointer().run(PRODUCTION).outcome()).isEqualTo(Outcome.WRITTEN);
    rig.append(a, 2);
    rig.db.clock.advance(Duration.ofMinutes(5));
    Round second = rig.checkpointer().run(PRODUCTION);
    assertThat(second.outcome()).isEqualTo(Outcome.WRITTEN);
    assertThat(second.written().leaves()).extracting(l -> l.leaf().scope()).containsExactly(a);
    assertThat(rig.db.verify(PRODUCTION).passed()).isTrue();
  }

  /** (a) Último do banco igual à última chave: segue. */
  @Test
  void lastInTheDatabaseEqualToTheLastKeyGoesOn() throws SQLException {
    rig.append(b, 1);
    rig.db.clock.advance(Duration.ofMinutes(5));

    Round round = rig.checkpointer().run(PRODUCTION);

    assertThat(round.outcome()).isEqualTo(Outcome.WRITTEN);
    assertThat(round.steps()).containsExactly(new Written(3));
    assertThat(rig.halts(PRODUCTION)).isEmpty();
    assertThat(rig.db.verify(PRODUCTION).passed()).isTrue();
  }

  /**
   * (b) Queda entre a WORM e o banco: o objeto do 3 está gravado e a linha não. A rodada seguinte
   * regrava a linha a partir do objeto, registra a restauração, confere as folhas e grava o 4 na
   * mesma rodada, com o registro da restauração antes do checkpoint seguinte.
   */
  @Test
  void crashBetweenTheWormAndTheDatabaseIsRestoredAndTheNextIsWrittenInTheSameRound()
      throws SQLException {
    rig.append(b, 1);
    rig.db.clock.advance(Duration.ofMinutes(5));
    Checkpointer crashing =
        rig.checkpointer(
            new Checkpointer.Hooks(
                () -> {},
                () -> {
                  throw new IllegalStateException("crash after the WORM write");
                }));
    assertThatThrownBy(() -> crashing.run(PRODUCTION)).hasMessage("crash after the WORM write");
    assertThat(rig.worm.versions(CheckpointWorm.key(PRODUCTION, 3))).containsExactly("1");
    assertThat(rig.ids(PRODUCTION)).containsExactly(1L, 2L);

    rig.append(a, 1);
    rig.db.clock.advance(Duration.ofMinutes(5));
    Round round = rig.checkpointer().run(PRODUCTION);

    assertThat(round.outcome()).isEqualTo(Outcome.WRITTEN);
    assertThat(round.steps())
        .containsExactly(
            new Restored(3), new Alerted(AnchorAlert.RESTORED_FROM_WORM, 3, null), new Written(4));
    assertThat(round.restored().id()).isEqualTo(3);
    assertThat(rig.ids(PRODUCTION)).containsExactly(1L, 2L, 3L, 4L);
    StoredCheckpoint restored = rig.row(PRODUCTION, 3).orElseThrow();
    assertThat(
            CheckpointObject.matches(
                restored, restored.wormKey(), "1", rig.wormObject(PRODUCTION, 3)))
        .isTrue();
    assertThat(round.written().header().prevCheckpointHash()).isEqualTo(restored.checkpointHash());
    assertThat(rig.halts(PRODUCTION)).isEmpty();
    assertThat(rig.db.verify(PRODUCTION).passed()).isTrue();
  }

  /**
   * (c) Só o último apagado do banco e um evento coberto por ele alterado com o hash recalculado: o
   * job regrava, registra a restauração, a folha não confere, emite {@code anchor_divergence} e não
   * grava o seguinte.
   */
  @Test
  void onlyTheLastDeletedWithACoveredEventAlteredIsRestoredThenHalts() throws SQLException {
    rig.deleteCheckpoint(PRODUCTION, 2);
    rewriteLastEvent(a);
    rig.append(b, 1);
    rig.db.clock.advance(Duration.ofMinutes(5));

    Round round = rig.checkpointer().run(PRODUCTION);

    assertThat(round.outcome()).isEqualTo(Outcome.HALTED);
    assertThat(round.haltReason()).isEqualTo(HaltReason.RESTORED_LEAF_MISMATCH);
    assertThat(round.steps())
        .containsExactly(
            new Restored(2),
            new Alerted(AnchorAlert.RESTORED_FROM_WORM, 2, null),
            new Alerted(AnchorAlert.DIVERGENCE, 2, HaltReason.RESTORED_LEAF_MISMATCH));
    assertThat(rig.ids(PRODUCTION)).containsExactly(1L, 2L);
    assertThat(rig.worm.list("checkpoints/production/")).hasSize(2);
    assertThat(rig.halts(PRODUCTION)).containsExactly("restored_leaf_mismatch 2");
  }

  /**
   * (d) Cauda de dois checkpoints apagada, e também a de todos: o job não grava, emite {@code
   * anchor_divergence}, e a escrita condicional da WORM recusa reusar o id que sobrou livre.
   */
  @ParameterizedTest
  @ValueSource(longs = {2, 1})
  void deletedTailHaltsAndTheConditionalWriteRefusesTheFreeId(long fromId) throws SQLException {
    rig.db.clock.advance(Duration.ofHours(1));
    assertThat(rig.checkpointer().run(PRODUCTION).written().id()).isEqualTo(3);
    for (long id = 3; id >= fromId; id--) {
      rig.deleteCheckpoint(PRODUCTION, id);
    }
    rig.append(b, 1);
    rig.db.clock.advance(Duration.ofMinutes(5));

    Round round = rig.checkpointer().run(PRODUCTION);

    assertThat(round.outcome()).isEqualTo(Outcome.HALTED);
    assertThat(round.steps())
        .containsExactly(new Alerted(AnchorAlert.DIVERGENCE, 3, HaltReason.CHECKPOINTS_MISSING));
    assertThat(rig.halts(PRODUCTION)).containsExactly("checkpoints_missing 3");
    assertThat(rig.ids(PRODUCTION)).hasSize((int) fromId - 1);
    assertThat(rig.productionTsa.requests()).isEqualTo(3);
    String freeKey = CheckpointWorm.key(PRODUCTION, fromId);
    assertThatThrownBy(() -> rig.worm.putIfAbsent(freeKey, new byte[] {1}))
        .isInstanceOf(WormObjectExistsException.class);
    assertThat(rig.worm.versions(freeKey)).containsExactly("1");
  }

  /**
   * (e) Último do banco diferente do objeto da mesma chave: o atacante altera um evento coberto,
   * refaz o 2 para a cadeia reescrita com um carimbo novo 4 minutos depois e aponta a chave e a
   * versão do objeto. O job não grava e emite {@code anchor_divergence}.
   */
  @Test
  void lastDifferentFromTheObjectOfTheSameKeyHalts() throws SQLException {
    rewriteLastEvent(a);
    Instant createdAt = rig.row(PRODUCTION, 2).orElseThrow().header().createdAt();
    rig.db.forgeCheckpoints(
        PRODUCTION, 2, id -> createdAt, id -> createdAt.plus(Duration.ofMinutes(4)));
    rig.db.attack(admin ->
        VerifyDatabase.exec(
            admin,
            "UPDATE public.audit_checkpoint SET worm_version_id = '1' WHERE environment = ?",
            PRODUCTION));
    assertThat(rig.db.verify(PRODUCTION).passed())
        .as("o checkpoint refeito passa na verificação só com o banco")
        .isTrue();
    rig.append(b, 1);
    rig.db.clock.advance(Duration.ofMinutes(5));

    Round round = rig.checkpointer().run(PRODUCTION);

    assertThat(round.outcome()).isEqualTo(Outcome.HALTED);
    assertThat(round.steps())
        .containsExactly(new Alerted(AnchorAlert.DIVERGENCE, 2, HaltReason.CHECKPOINT_DIFFERS));
    assertThat(rig.ids(PRODUCTION)).containsExactly(1L, 2L);
    assertThat(rig.worm.list("checkpoints/production/")).hasSize(2);
  }

  /**
   * Falta no banco só o último da WORM, mas o anterior do banco foi refeito: o atacante reescreve
   * de forma consistente o escopo {@code b}, coberto só pelo 1, refaz o 1 e o 2 com carimbo novo,
   * aponta a chave e a versão originais da WORM e apaga o 2. A verificação só com o banco passa; o
   * job compara o 1 do banco com o objeto dele, não regrava o 2 e para com {@code
   * checkpoint_differs}.
   */
  @Test
  void previousRedoneInTheDatabaseWithTheLastDeletedHaltsWithoutRestoring() throws SQLException {
    rewriteLastEvent(b);
    Instant first = rig.row(PRODUCTION, 1).orElseThrow().header().createdAt();
    Instant second = rig.row(PRODUCTION, 2).orElseThrow().header().createdAt();
    rig.db.forgeCheckpoints(
        PRODUCTION,
        1,
        id -> id == 1 ? first : second,
        id -> (id == 1 ? first : second).plus(Duration.ofMinutes(4)));
    rig.db.attack(admin ->
        VerifyDatabase.exec(
            admin,
            "UPDATE public.audit_checkpoint SET worm_version_id = '1', worm_key ="
                + " 'checkpoints/production/' || lpad(id::text, 20, '0') WHERE environment = ?",
            PRODUCTION));
    rig.deleteCheckpoint(PRODUCTION, 2);
    assertThat(rig.db.verify(PRODUCTION).passed())
        .as("o anterior refeito passa na verificação só com o banco")
        .isTrue();
    rig.append(a, 1);
    rig.db.clock.advance(Duration.ofMinutes(5));

    Round round = rig.checkpointer().run(PRODUCTION);

    assertThat(round.outcome()).isEqualTo(Outcome.HALTED);
    assertThat(round.haltReason()).isEqualTo(HaltReason.CHECKPOINT_DIFFERS);
    assertThat(round.steps())
        .containsExactly(new Alerted(AnchorAlert.DIVERGENCE, 2, HaltReason.CHECKPOINT_DIFFERS));
    assertThat(round.restored()).isNull();
    assertThat(rig.ids(PRODUCTION)).containsExactly(1L);
    assertThat(rig.halts(PRODUCTION)).containsExactly("checkpoint_differs 2");
  }

  /**
   * Falta no banco só o último da WORM, e a chave do anterior tem uma segunda versão: o job não
   * regrava e para com {@code anchor_extra_version} no anterior.
   */
  @Test
  void previousKeyWithASecondVersionHaltsWithoutRestoring() throws SQLException {
    VersionAppendingWorm versioned = new VersionAppendingWorm();
    rig.reset();
    rig.worm = versioned;
    AuditScope scope = rig.envelopeWithEvents(PRODUCTION, 1);
    assertThat(rig.checkpointer().run(PRODUCTION).written().id()).isEqualTo(1);
    rig.append(scope, 1);
    rig.db.clock.advance(Duration.ofMinutes(5));
    assertThat(rig.checkpointer().run(PRODUCTION).written().id()).isEqualTo(2);
    versioned.appendVersion(CheckpointWorm.key(PRODUCTION, 1), new byte[] {'{', '}'});
    rig.deleteCheckpoint(PRODUCTION, 2);
    rig.append(scope, 1);
    rig.db.clock.advance(Duration.ofMinutes(5));

    Round round = rig.checkpointer().run(PRODUCTION);

    assertThat(round.outcome()).isEqualTo(Outcome.HALTED);
    assertThat(round.steps())
        .containsExactly(new Alerted(AnchorAlert.EXTRA_VERSION, 1, HaltReason.EXTRA_VERSION));
    assertThat(round.restored()).isNull();
    assertThat(rig.ids(PRODUCTION)).containsExactly(1L);
  }

  /** (f) Chave da WORM com mais de uma versão: {@code anchor_extra_version} e parada. */
  @Test
  void keyWithMoreThanOneVersionHaltsWithExtraVersion() throws SQLException {
    VersionAppendingWorm versioned = new VersionAppendingWorm();
    rig.reset();
    rig.worm = versioned;
    AuditScope scope = rig.envelopeWithEvents(PRODUCTION, 1);
    assertThat(rig.checkpointer().run(PRODUCTION).written().id()).isEqualTo(1);
    rig.append(scope, 1);
    rig.db.clock.advance(Duration.ofMinutes(5));
    assertThat(rig.checkpointer().run(PRODUCTION).written().id()).isEqualTo(2);
    String key = CheckpointWorm.key(PRODUCTION, 2);
    versioned.appendVersion(key, new byte[] {'{', '}'});
    rig.append(scope, 1);
    rig.db.clock.advance(Duration.ofMinutes(5));

    Round round = rig.checkpointer().run(PRODUCTION);

    assertThat(round.outcome()).isEqualTo(Outcome.HALTED);
    assertThat(round.steps())
        .containsExactly(new Alerted(AnchorAlert.EXTRA_VERSION, 2, HaltReason.EXTRA_VERSION));
    assertThat(rig.halts(PRODUCTION)).containsExactly("extra_version 2");
    assertThat(rig.ids(PRODUCTION)).containsExactly(1L, 2L);
  }

  /**
   * (l) Último checkpoint apagado e o conteúdo de um evento da folha alterado sem recalcular o
   * hash: a conferência do job compara só o hash gravado, então ele regrava, registra a restauração
   * e segue sem divergência. O verificador da cadeia reprova com {@code HASH_MISMATCH}. O teste
   * afirma o limite da conferência do job.
   */
  @Test
  void contentAlteredWithoutTheHashPassesTheJobButTheChainVerifierFails() throws SQLException {
    rig.deleteCheckpoint(PRODUCTION, 2);
    long seq = rig.db.events(PRODUCTION, a).getLast().seq();
    rig.db.attack(admin ->
        VerifyDatabase.exec(
            admin,
            "UPDATE public.audit_event SET payload = '{\"n\":999}'::jsonb WHERE environment = ?"
                + " AND scope_id = ? AND seq = ?",
            PRODUCTION,
            a.id(),
            seq));
    rig.append(b, 1);
    rig.db.clock.advance(Duration.ofMinutes(5));

    Round round = rig.checkpointer().run(PRODUCTION);

    assertThat(round.outcome()).isEqualTo(Outcome.WRITTEN);
    assertThat(round.steps())
        .containsExactly(
            new Restored(2), new Alerted(AnchorAlert.RESTORED_FROM_WORM, 2, null), new Written(3));
    assertThat(rig.halts(PRODUCTION)).isEmpty();
    VerificationReport report = rig.db.verify(PRODUCTION);
    assertThat(report.passed()).isFalse();
    assertThat(reasonsOf(report, a)).contains(Reason.HASH_MISMATCH);
  }

  /**
   * (m) Último checkpoint apagado e outro escopo, coberto só pelo anterior, reescrito de forma
   * consistente: as folhas do regravado conferem, o job segue sem divergência, e o verificador da
   * cadeia reprova com {@code ANCHORED_HEAD_MISMATCH} no escopo reescrito.
   */
  @Test
  void otherScopeRewrittenUnderThePreviousPassesTheJobButTheChainVerifierFails()
      throws SQLException {
    rig.deleteCheckpoint(PRODUCTION, 2);
    rewriteLastEvent(b);
    AuditScope c = rig.envelopeWithEvents(PRODUCTION, 1);
    rig.db.clock.advance(Duration.ofMinutes(5));

    Round round = rig.checkpointer().run(PRODUCTION);

    assertThat(round.outcome()).isEqualTo(Outcome.WRITTEN);
    assertThat(round.steps())
        .containsExactly(
            new Restored(2), new Alerted(AnchorAlert.RESTORED_FROM_WORM, 2, null), new Written(3));
    assertThat(round.written().leaves()).extracting(l -> l.leaf().scope()).containsExactly(c);
    assertThat(rig.halts(PRODUCTION)).isEmpty();
    VerificationReport report = rig.db.verify(PRODUCTION);
    assertThat(report.passed()).isFalse();
    assertThat(reasonsOf(report, b)).contains(Reason.ANCHORED_HEAD_MISMATCH);
  }

  /** Reescreve o escopo com o payload do último evento trocado e os hashes recalculados. */
  private static void rewriteLastEvent(AuditScope scope) throws SQLException {
    List<Event> events = new ArrayList<>(rig.db.events(PRODUCTION, scope));
    Event last = events.removeLast();
    events.add(
        new Event(
            last.seq(),
            last.organizationId(),
            last.accountId(),
            last.prevHash(),
            last.hash(),
            last.type(),
            last.occurredAt(),
            last.actorType(),
            last.actorId(),
            last.onBehalfOf(),
            "{\"n\": 777}"));
    rig.db.rewrite(PRODUCTION, scope, events);
  }

  private static Set<Reason> reasonsOf(VerificationReport report, AuditScope scope) {
    return report.scopes().stream()
        .filter(result -> result.scope().equals(scope))
        .map(ScopeResult::findings)
        .flatMap(List::stream)
        .map(Finding::reason)
        .collect(Collectors.toSet());
  }
}
