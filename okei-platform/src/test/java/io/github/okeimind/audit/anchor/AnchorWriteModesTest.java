package io.github.okeimind.audit.anchor;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.audit.anchor.Checkpointer.Outcome;
import io.github.okeimind.audit.anchor.Checkpointer.Round;
import io.github.okeimind.shared.WormPort;
import io.github.okeimind.shared.adapters.worm.SimulatedWorm;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Duas rodadas juntas, como quando a trava vence antes da hora, com o adaptador do provedor nos
 * dois modos de escrita: a segunda lê a mesma última chave antes de a primeira gravar.
 */
class AnchorWriteModesTest {

  private static final String ENVIRONMENT = "production";
  private static final String KEY = CheckpointWorm.key(ENVIRONMENT, 1);

  private final UnitRig rig = new UnitRig(Instant.parse("2026-12-24T03:30:00.250Z"));
  private SimulatedWorm provider;

  @BeforeEach
  void start() {
    provider = SimulatedWorm.start(rig.clock);
    rig.store.heads(ENVIRONMENT, List.of(UnitRig.head("a", 1)));
  }

  @AfterEach
  void stop() {
    provider.close();
  }

  private Checkpointer checkpointer(WormPort worm, Runnable beforeTheWrite) {
    return new Checkpointer(
        rig.store,
        worm,
        rig.timestamps,
        rig.clock,
        rig.metrics,
        new Checkpointer.Hooks(beforeTheWrite, () -> {}));
  }

  /** A rodada atrasada, com outra inteira entre o carimbo e a gravação dela. */
  private void twoRoundsTogether(WormPort worm) {
    List<Outcome> outcomes = new ArrayList<>();
    Checkpointer other = checkpointer(worm, () -> {});
    Checkpointer late = checkpointer(worm, () -> outcomes.add(other.run(ENVIRONMENT).outcome()));
    outcomes.add(late.run(ENVIRONMENT).outcome());
    assertThat(outcomes).containsExactly(Outcome.WRITTEN, Outcome.KEY_TAKEN);
  }

  private Round nextRound(WormPort worm) {
    rig.store.heads(ENVIRONMENT, List.of(UnitRig.head("a", 2)));
    rig.clock.advance(Duration.ofMinutes(5));
    return checkpointer(worm, () -> {}).run(ENVIRONMENT);
  }

  private double alerts() {
    return rig.registry
        .get(AnchorMetrics.ALERTS)
        .tags("alert", "anchor_extra_version", "environment", ENVIRONMENT)
        .counter()
        .count();
  }

  @Test
  void withTheConditionalWriteTheSecondIsRefusedAndTheEnvironmentGoesOn() {
    WormPort worm = provider.conditional();

    twoRoundsTogether(worm);

    assertThat(worm.versions(KEY)).hasSize(1);
    assertThat(nextRound(worm).outcome()).isEqualTo(Outcome.WRITTEN);
    assertThat(rig.store.halts).isEmpty();
    assertThat(alerts()).isZero();
  }

  @Test
  void withoutTheConditionTheSecondVersionHaltsTheEnvironmentWithTheAlert() {
    WormPort worm = provider.unconditional();

    twoRoundsTogether(worm);

    assertThat(worm.versions(KEY)).hasSize(2);
    assertThat(nextRound(worm).outcome()).isEqualTo(Outcome.HALTED);
    assertThat(alerts()).isEqualTo(1);
    assertThat(rig.store.halts.get(ENVIRONMENT))
        .singleElement()
        .satisfies(halt -> assertThat(halt.reason()).isEqualTo(HaltReason.EXTRA_VERSION));
    assertThat(nextRound(worm).outcome()).as("até o reconhecimento").isEqualTo(Outcome.HALTED);
    assertThat(rig.store.checkpointIdsAfter(ENVIRONMENT, 0)).containsExactly(1L);
  }
}
