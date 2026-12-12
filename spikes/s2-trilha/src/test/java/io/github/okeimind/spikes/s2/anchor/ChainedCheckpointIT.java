package io.github.okeimind.spikes.s2.anchor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.spikes.s2.AnchorPki;
import io.github.okeimind.spikes.s2.SimulatedClock;
import io.github.okeimind.spikes.s2.anchor.Checkpointer.Divergence;
import io.github.okeimind.spikes.s2.anchor.Checkpointer.Outcome;
import io.github.okeimind.spikes.s2.anchor.Checkpointer.Signal;
import io.github.okeimind.spikes.s2.verify.Issue;
import io.github.okeimind.spikes.s2.verify.Issue.Kind;
import io.github.okeimind.spikes.s2.verify.VerificationReport;
import io.github.okeimind.spikes.s2.worm.WormViolationException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Checkpoint encadeado, gravado primeiro na WORM, com o anterior lido da WORM, e checkpoint de
 * batimento. Cada caso do job diante da WORM é um teste.
 */
class ChainedCheckpointIT {

  private static final Instant START = Instant.parse("2026-12-08T09:00:00Z");
  private static final String EMPTY_ROOT =
      "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";

  private static SimulatedClock clock;
  private static AnchorPki tsa;

  private AnchorFixture f;

  @BeforeAll
  static void startTsa() throws Exception {
    clock = new SimulatedClock(START);
    tsa = AnchorPki.start(clock);
  }

  @AfterAll
  static void stopTsa() {
    tsa.close();
  }

  @BeforeEach
  void setUp() {
    clock.set(START);
    f = new AnchorFixture(clock, tsa);
  }

  /**
   * Escopo com {@code perCheckpoint} eventos por checkpoint, ancorado em {@code count} checkpoints.
   */
  private String chainWithCheckpoints(int count, int perCheckpoint) throws Exception {
    String scope = f.newScopeWithEvents(perCheckpoint);
    f.checkpoint().orElseThrow();
    for (int i = 1; i < count; i++) {
      f.append(scope, perCheckpoint);
      f.checkpoint().orElseThrow();
    }
    return scope;
  }

  private static boolean sameBytes(Checkpoint a, Checkpoint b) {
    return Arrays.equals(CheckpointWorm.encode(a), CheckpointWorm.encode(b));
  }

  private static void assertSingleVersionEach(CheckpointWorm worm, List<Long> ids) {
    for (long id : ids) {
      assertThat(worm.versions(id)).hasSize(1);
    }
  }

  // Encadeamento e carimbo do cabeçalho

  @Test
  void checkpointsAreChainedAndAlteringThePreviousAfterTheNextIsStampedFailsTheNext()
      throws Exception {
    String scope = f.newScopeWithEvents(2);
    Checkpoint first = f.checkpoint().orElseThrow();
    f.append(scope, 2);
    Checkpoint second = f.checkpoint().orElseThrow();

    assertThat(first.prevCheckpointHash()).isNull();
    assertThat(second.prevCheckpointHash()).isEqualTo(first.checkpointHash());
    assertThat(second.checkpointHash()).isEqualTo(second.recomputeHash());
    assertThat(f.verify(f.verifier, scope).passed()).isTrue();

    // O checkpoint 1 é refeito por inteiro e carimbado de novo, consistente em si mesmo
    f.alterEventConsistently(scope, 1);
    f.attacker.forgeCheckpoint(1, tsa.stamper(), clock, null);

    VerificationReport report = f.verify(f.verifier, scope);
    assertThat(report.passed()).isFalse();
    assertThat(report.checkpointIssues())
        .containsExactly(new Issue(Kind.PREVIOUS_CHECKPOINT_MISMATCH, null, 0, 2));
  }

  @Test
  void objectGoesToTheWormBeforeTheRowAndTheRowPointsToItsKeyAndVersion() throws Exception {
    f.newScopeWithEvents(3);
    Checkpoint written = f.checkpoint().orElseThrow();

    String key = "checkpoints/test/00000000000000000001";
    assertThat(f.worm.key(1)).isEqualTo(key);
    assertThat(f.wormStore.list("checkpoints")).containsExactly(key);
    List<CheckpointWorm.StoredVersion> versions = f.worm.versions(1);
    assertThat(versions).hasSize(1);
    Checkpoint row = f.checkpoints().getFirst();
    assertThat(row.wormKey()).isEqualTo(key);
    assertThat(row.wormVersionId()).isEqualTo(versions.getFirst().versionId());
    assertThat(f.worm.matches(row, 1, versions.getFirst())).isTrue();
    // Comparações de bytes sem imprimir o objeto, que leva o carimbo inteiro
    assertThat(sameBytes(f.worm.oldest(1), written)).isTrue();
    // O objeto não leva dado de tenant: só escopo, seq, hashes e o carimbo
    String object = new String(versions.getFirst().content(), StandardCharsets.UTF_8);
    assertThat(object.contains("organization") || object.contains("account")).isFalse();
  }

  // Batimento

  @Test
  void heartbeatWritesAnEmptyCheckpointWhenTheLastIsOneHourOldAndNothingAdvanced()
      throws Exception {
    // Sem nenhum checkpoint, não há batimento
    clock.advance(Duration.ofHours(3));
    assertThat(f.run().outcome()).isEqualTo(Outcome.IDLE);

    String scope = f.newScopeWithEvents(2);
    Checkpoint first = f.checkpoint().orElseThrow();

    clock.advance(Duration.ofMinutes(59));
    Checkpointer.Run early = f.run();
    assertThat(early.outcome()).isEqualTo(Outcome.IDLE);
    assertThat(clock.instant())
        .isEqualTo(first.createdAt().plus(Duration.ofMinutes(59).plusSeconds(30)));

    // A rodada seguinte avança 30 s: o último passa a ter exatamente 1 h
    Checkpointer.Run due = f.run();
    assertThat(due.outcome()).isEqualTo(Outcome.WRITTEN);
    Checkpoint heartbeat = due.written();
    assertThat(heartbeat).isNotNull();
    assertThat(heartbeat.createdAt()).isEqualTo(first.createdAt().plus(Checkpointer.HEARTBEAT));
    assertThat(heartbeat.leafCount()).isZero();
    assertThat(heartbeat.leaves()).isEmpty();
    assertThat(heartbeat.merkleRoot()).isEqualTo(EMPTY_ROOT);
    assertThat(heartbeat.prevCheckpointHash()).isEqualTo(first.checkpointHash());
    assertThat(f.worm.ids()).containsExactly(1L, 2L);

    VerificationReport report = f.verify(f.verifier, scope);
    assertThat(report.passed()).isTrue();
    assertThat(report.scope(scope).anchoredSeq()).isEqualTo(2);
  }

  // Job diante da WORM

  @Test
  void crashBetweenTheWormAndTheDatabaseIsRestoredFromTheWormAndTheJobGoesOn() throws Exception {
    String scope = f.newScopeWithEvents(2);
    f.checkpoint().orElseThrow();
    f.append(scope, 2);

    Checkpointer crashing =
        new Checkpointer(
            tsa.stamper(),
            clock,
            f.worm,
            () -> {
              throw new IllegalStateException("simulated crash after the WORM write");
            });
    assertThatThrownBy(() -> f.run(crashing)).isInstanceOf(IllegalStateException.class);
    // Objeto do 2 na WORM, linha do 2 não
    assertThat(f.worm.ids()).containsExactly(1L, 2L);
    assertThat(f.checkpoints()).extracting(Checkpoint::id).containsExactly(1L);

    f.append(scope, 1);
    Checkpointer.Run next = f.run();

    assertThat(next.signals()).containsExactly(Signal.ANCHOR_RESTORED_FROM_WORM);
    assertThat(next.restored()).isNotNull();
    assertThat(next.restored().id()).isEqualTo(2);
    assertThat(next.outcome()).isEqualTo(Outcome.WRITTEN);
    assertThat(next.written()).isNotNull();
    assertThat(next.written().id()).isEqualTo(3);
    assertThat(next.written().prevCheckpointHash()).isEqualTo(next.restored().checkpointHash());
    List<Checkpoint> rows = f.checkpoints();
    assertThat(rows).extracting(Checkpoint::id).containsExactly(1L, 2L, 3L);
    assertThat(f.worm.matches(rows.get(1), 2, f.worm.versions(2).getFirst())).isTrue();
    assertSingleVersionEach(f.worm, List.of(1L, 2L, 3L));
    assertThat(f.verify(f.verifier, scope).passed()).isTrue();
    assertThat(f.verifyFull(scope).passed()).isTrue();
  }

  /** Cauda de dois checkpoints apagada do banco, e também todos, com um evento coberto alterado. */
  @ParameterizedTest
  @ValueSource(longs = {2, 1})
  void deletedTailStopsWithDivergenceAndTheConditionalWriteRefusesToReuseAnId(long fromId)
      throws Exception {
    String scope = chainWithCheckpoints(3, 2);
    f.attacker.deleteCheckpointsFrom(fromId);
    f.alterEventConsistently(scope, 5);
    f.append(scope, 1);

    Checkpointer.Run run = f.run();

    assertThat(run.outcome()).isEqualTo(Outcome.DIVERGENCE);
    assertThat(run.divergence()).isEqualTo(Divergence.CHECKPOINTS_MISSING_IN_DATABASE);
    assertThat(run.signals()).containsExactly(Signal.ANCHOR_DIVERGENCE);
    assertThat(run.written()).isNull();
    assertThat(run.restored()).isNull();
    assertThat(f.checkpoints()).extracting(Checkpoint::id).allMatch(id -> id < fromId);
    assertThat(f.worm.ids()).containsExactly(1L, 2L, 3L);
    assertSingleVersionEach(f.worm, List.of(1L, 2L, 3L));

    // O id que sobrou livre no banco já está na WORM
    Checkpoint reused = f.worm.oldest(fromId);
    assertThatThrownBy(() -> f.worm.putIfAbsent(reused)).isInstanceOf(WormViolationException.class);
    assertThat(f.worm.versions(fromId)).hasSize(1);
  }

  @Test
  void lastCheckpointDifferentFromItsWormObjectStopsWithDivergence() throws Exception {
    String scope = chainWithCheckpoints(2, 2);
    f.alterEventConsistently(scope, 3);
    // Carimbo novo da mesma TSA, 4 minutos depois, sem mexer no instante do checkpoint
    clock.advance(Duration.ofMinutes(4));
    f.attacker.forgeCheckpoint(2, tsa.stamper(), clock, null);
    assertThat(f.verify(f.verifier, scope).passed()).isTrue();
    f.append(scope, 1);

    Checkpointer.Run run = f.run();

    assertThat(run.outcome()).isEqualTo(Outcome.DIVERGENCE);
    assertThat(run.divergence()).isEqualTo(Divergence.LAST_CHECKPOINT_DIFFERS);
    assertThat(run.signals()).containsExactly(Signal.ANCHOR_DIVERGENCE);
    assertThat(f.checkpoints()).extracting(Checkpoint::id).containsExactly(1L, 2L);
    assertThat(f.worm.ids()).containsExactly(1L, 2L);
  }

  @Test
  void onlyTheLastDeletedWithACoveredEventAlteredIsRestoredThenStopsWithDivergence()
      throws Exception {
    String scope = chainWithCheckpoints(2, 2);
    f.attacker.deleteCheckpoint(2);
    // O evento 3 era coberto só pelo checkpoint apagado: a cabeça no seq 4 muda
    f.alterEventConsistently(scope, 3);
    f.append(scope, 1);
    // Sem o último, a verificação só com o banco passa: os eventos 3 e 4 ficam sem âncora
    assertThat(f.verify(f.verifier, scope).passed()).isTrue();
    // A verificação completa feita antes da rodada reprova
    assertThat(f.verifyFull(scope).passed()).isFalse();

    Checkpointer.Run run = f.run();

    assertThat(run.signals())
        .containsExactly(Signal.ANCHOR_RESTORED_FROM_WORM, Signal.ANCHOR_DIVERGENCE);
    assertThat(run.outcome()).isEqualTo(Outcome.DIVERGENCE);
    assertThat(run.divergence()).isEqualTo(Divergence.RESTORED_LEAVES_DO_NOT_MATCH_EVENTS);
    assertThat(run.written()).isNull();
    // A linha regravada fica; o checkpoint seguinte não é gravado
    assertThat(f.checkpoints()).extracting(Checkpoint::id).containsExactly(1L, 2L);
    assertThat(f.worm.ids()).containsExactly(1L, 2L);
    // Com a linha de volta, a verificação depois da rodada reprova
    VerificationReport after = f.verify(f.verifier, scope);
    assertThat(after.passed()).isFalse();
    assertThat(after.scope(scope).issues())
        .extracting(Issue::kind)
        .containsExactly(Kind.ANCHORED_HEAD_MISMATCH);

    // Limite medido: a parada vale para a rodada. Na seguinte, o banco já é igual à WORM, e o job
    // grava o checkpoint 3 sobre a cadeia reescrita; a verificação continua reprovando no 2
    Checkpointer.Run again = f.run();
    assertThat(again.signals()).isEmpty();
    assertThat(again.outcome()).isEqualTo(Outcome.WRITTEN);
    VerificationReport later = f.verify(f.verifier, scope);
    assertThat(later.passed()).isFalse();
    assertThat(later.scope(scope).issues())
        .extracting(Issue::kind, Issue::checkpointId)
        .containsExactly(org.assertj.core.groups.Tuple.tuple(Kind.ANCHORED_HEAD_MISMATCH, 2L));
  }

  @Test
  void onlyTheLastDeletedWithTheEventsIntactIsRestoredAndTheNextIsWritten() throws Exception {
    String scope = chainWithCheckpoints(2, 2);
    Checkpoint deleted = f.checkpoints().getLast();
    f.attacker.deleteCheckpoint(2);
    f.append(scope, 1);
    assertThat(f.verifyFull(scope).passed()).isFalse();

    Checkpointer.Run run = f.run();

    // O seguinte só é gravado com o registro da restauração na mesma rodada
    assertThat(run.signals()).containsExactly(Signal.ANCHOR_RESTORED_FROM_WORM);
    assertThat(run.outcome()).isEqualTo(Outcome.WRITTEN);
    assertThat(run.restored()).isNotNull();
    assertThat(sameBytes(run.restored(), deleted)).isTrue();
    assertThat(run.written()).isNotNull();
    assertThat(run.written().id()).isEqualTo(3);
    assertThat(run.written().prevCheckpointHash()).isEqualTo(deleted.checkpointHash());
    assertThat(f.checkpoints()).extracting(Checkpoint::id).containsExactly(1L, 2L, 3L);
    assertThat(f.verify(f.verifier, scope).passed()).isTrue();
    assertThat(f.verifyFull(scope).passed()).isTrue();
  }
}
