package io.github.okeimind.audit.anchor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.audit.anchor.Checkpointer.Hooks;
import io.github.okeimind.audit.anchor.Checkpointer.Outcome;
import io.github.okeimind.audit.anchor.Checkpointer.Round;
import io.github.okeimind.audit.verify.AnchorLeaf;
import io.github.okeimind.shared.WormPort;
import io.github.okeimind.shared.adapters.worm.SimulatedWorm;
import io.github.okeimind.shared.adapters.worm.SimulatedWorm.Provider;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * A chave do checkpoint que já existe quando a rodada vai gravar, com o adaptador do provedor e os
 * três jeitos de ele tratar a condição: outra rodada junta, uma queda entre a WORM e o banco, a
 * resposta perdida e a listagem que falha.
 */
class AnchorWriteModesTest {

  private static final String ENVIRONMENT = "production";
  private static final String KEY = CheckpointWorm.key(ENVIRONMENT, 1);
  private static final AnchorLeaf HEAD = UnitRig.head("a", 1);

  private final UnitRig rig = new UnitRig(Instant.parse("2026-12-24T03:30:00.250Z"));
  private SimulatedWorm provider;

  @BeforeEach
  void start() {
    provider = SimulatedWorm.start(rig.clock);
    rig.store.heads(ENVIRONMENT, List.of(HEAD));
    rig.store.eventHash(ENVIRONMENT, HEAD, HEAD.headHash());
  }

  @AfterEach
  void stop() {
    provider.close();
  }

  private Checkpointer checkpointer(WormPort worm, Hooks hooks) {
    return new Checkpointer(rig.store, worm, rig.timestamps, rig.clock, rig.metrics, hooks);
  }

  private Checkpointer checkpointer(WormPort worm) {
    return checkpointer(worm, Hooks.NONE);
  }

  /** Uma rodada em que algo acontece enquanto a TSA não responde. */
  private Outcome runWithASlowStamp(WormPort worm, Runnable meanwhile) {
    rig.timestamps.duringNextStamp(meanwhile);
    return checkpointer(worm).run(ENVIRONMENT).outcome();
  }

  private Round nextRound(WormPort worm) {
    rig.store.heads(ENVIRONMENT, List.of(UnitRig.head("a", 2)));
    rig.clock.advance(Duration.ofMinutes(5));
    return checkpointer(worm).run(ENVIRONMENT);
  }

  private void theNextRoundGoesOn(WormPort worm) {
    assertThat(nextRound(worm).outcome()).isEqualTo(Outcome.WRITTEN);
    assertThat(rig.store.checkpointIdsAfter(ENVIRONMENT, 0)).containsExactly(1L, 2L);
    assertThat(worm.versions(KEY)).hasSize(1);
    assertThat(rig.store.halts).isEmpty();
    assertThat(alerts()).isZero();
  }

  private double alerts() {
    return rig.registry
        .get(AnchorMetrics.ALERTS)
        .tags("alert", "anchor_extra_version", "environment", ENVIRONMENT)
        .counter()
        .count();
  }

  /** A listagem do começo da rodada não basta: a outra cabe inteira no carimbo da atrasada. */
  @ParameterizedTest
  @EnumSource(Provider.class)
  void aWholeRoundDuringTheStampOfTheLateOneLeavesOneVersion(Provider kind) {
    WormPort worm = provider.port(kind);
    List<Outcome> outcomes = new ArrayList<>();

    outcomes.add(
        runWithASlowStamp(worm, () -> outcomes.add(checkpointer(worm).run(ENVIRONMENT).outcome())));

    assertThat(outcomes).containsExactly(Outcome.WRITTEN, Outcome.KEY_TAKEN);
    assertThat(provider.server.count("PutObject")).isEqualTo(1);
    theNextRoundGoesOn(worm);
  }

  /** As duas passam pela listagem com a chave vazia: a corrida que só a condição fecha. */
  @Test
  void twoRoundsThatFoundTheKeyEmptyLeaveOneVersionWithTheCondition() {
    WormPort worm = provider.conditional();

    bothWriteTogether(worm);

    theNextRoundGoesOn(worm);
  }

  @ParameterizedTest
  @EnumSource(value = Provider.class, names = "CONDITIONAL", mode = EnumSource.Mode.EXCLUDE)
  void twoRoundsThatFoundTheKeyEmptyHaltTheEnvironmentWithoutTheCondition(Provider kind) {
    WormPort worm = provider.port(kind);

    bothWriteTogether(worm);

    assertThat(worm.versions(KEY)).hasSize(2);
    assertThat(nextRound(worm).outcome()).isEqualTo(Outcome.HALTED);
    assertThat(alerts()).isEqualTo(1);
    assertThat(rig.store.halts.get(ENVIRONMENT))
        .singleElement()
        .satisfies(halt -> assertThat(halt.reason()).isEqualTo(HaltReason.EXTRA_VERSION));

    rig.store.acknowledge(ENVIRONMENT);
    Round acknowledged = nextRound(worm);
    assertThat(acknowledged.outcome()).as("reconhecer não destrava").isEqualTo(Outcome.HALTED);
    assertThat(acknowledged.haltReason()).isEqualTo(HaltReason.EXTRA_VERSION);
    assertThat(rig.store.checkpointIdsAfter(ENVIRONMENT, 0)).containsExactly(1L);
  }

  private void bothWriteTogether(WormPort worm) {
    List<Outcome> outcomes = new ArrayList<>();
    provider.server.beforeNextWrite(
        () -> outcomes.add(checkpointer(worm).run(ENVIRONMENT).outcome()));
    outcomes.add(checkpointer(worm).run(ENVIRONMENT).outcome());
    assertThat(outcomes).containsExactly(Outcome.WRITTEN, Outcome.KEY_TAKEN);
  }

  /** O objeto aparece na chave com o conteúdo da linha do banco, ou com outro. */
  @ParameterizedTest
  @CsvSource({
    "CONDITIONAL, true",
    "CONDITIONAL, false",
    "UNCONDITIONAL, true",
    "UNCONDITIONAL, false",
    "IGNORES_THE_CONDITION, true",
    "IGNORES_THE_CONDITION, false"
  })
  void anExistingKeyIsNeverWrittenAndItsContentIsComparedWithTheDatabase(
      Provider kind, boolean same) {
    WormPort worm = provider.port(kind);
    Instant now = rig.clock.instant().truncatedTo(ChronoUnit.MICROS);
    StoredCheckpoint row = Checkpointer.build(ENVIRONMENT, List.of(HEAD), null, now);
    StoredCheckpoint object =
        same ? row : Checkpointer.build(ENVIRONMENT, List.of(UnitRig.head("b", 1)), null, now);

    Outcome late =
        runWithASlowStamp(
            worm,
            () -> {
              String version =
                  provider.server.write(provider.production, KEY, CheckpointObject.encode(object));
              rig.store.insert(ENVIRONMENT, row.withWorm(KEY, version));
            });

    assertThat(late).isEqualTo(Outcome.KEY_TAKEN);
    assertThat(provider.server.count("PutObject")).isZero();
    if (same) {
      theNextRoundGoesOn(worm);
    } else {
      Round next = nextRound(worm);
      assertThat(next.outcome()).isEqualTo(Outcome.HALTED);
      assertThat(next.haltReason()).isEqualTo(HaltReason.CHECKPOINT_DIFFERS);
      assertThat(provider.server.count("PutObject")).isZero();
    }
  }

  /** A outra gravou na WORM e caiu antes do banco: a rodada seguinte regrava a linha dela. */
  @ParameterizedTest
  @EnumSource(Provider.class)
  void aRoundThatFellBetweenTheWormAndTheDatabaseIsRecovered(Provider kind) {
    WormPort worm = provider.port(kind);
    Hooks fall =
        new Hooks(
            () -> {},
            () -> {
              throw new IllegalStateException("fell");
            });

    Outcome late =
        runWithASlowStamp(
            worm,
            () ->
                assertThatThrownBy(() -> checkpointer(worm, fall).run(ENVIRONMENT))
                    .hasMessage("fell"));

    assertThat(late).isEqualTo(Outcome.KEY_TAKEN);
    assertThat(rig.store.checkpointIdsAfter(ENVIRONMENT, 0)).isEmpty();
    theNextRoundGoesOn(worm);
  }

  @ParameterizedTest
  @EnumSource(Provider.class)
  void aWriteWhoseResponseWasLostIsRecovered(Provider kind) {
    WormPort worm = provider.port(kind);
    provider.server.droppingBeforeTheResponse("PutObject");

    assertThat(checkpointer(worm).run(ENVIRONMENT).outcome()).isEqualTo(Outcome.WORM_UNAVAILABLE);
    assertThat(provider.server.stored(provider.production, KEY)).hasSize(1);
    assertThat(rig.store.checkpointIdsAfter(ENVIRONMENT, 0)).isEmpty();

    provider.server.healthy();
    theNextRoundGoesOn(worm);
  }

  /** Sem a listagem não se sabe se a chave existe: nada é gravado, e a seguinte tenta de novo. */
  @ParameterizedTest
  @EnumSource(Provider.class)
  void aListingThatFailsAfterTheStampWritesNothingAndTheNextRoundWrites(Provider kind) {
    WormPort worm = provider.port(kind);

    Outcome failed =
        runWithASlowStamp(
            worm,
            () ->
                provider.server.failing("ListObjectVersions", 503, "SlowDown", Integer.MAX_VALUE));

    assertThat(failed).isEqualTo(Outcome.WORM_UNAVAILABLE);
    assertThat(provider.server.count("PutObject")).isZero();
    assertThat(rig.store.halts).isEmpty();

    provider.server.healthy();
    assertThat(checkpointer(worm).run(ENVIRONMENT).outcome()).isEqualTo(Outcome.WRITTEN);
    assertThat(provider.server.stored(provider.production, KEY)).hasSize(1);
  }
}
