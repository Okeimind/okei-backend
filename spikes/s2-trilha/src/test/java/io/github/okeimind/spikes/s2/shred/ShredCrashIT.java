package io.github.okeimind.spikes.s2.shred;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.spikes.s2.KeystoreDatabase;
import io.github.okeimind.spikes.s2.TrailDatabase;
import io.github.okeimind.spikes.s2.keystore.Keystore.SignerKeyUnavailableException;
import io.github.okeimind.spikes.s2.shred.KeyShredder.Step;
import io.github.okeimind.spikes.s2.signer.Signers;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * Queda no meio da destruição: uma falha injetada logo depois de cada passo. Confere o estado que
 * fica, que nunca há chave apagada sem a lápide no WORM, que a verificação de invariante aponta a
 * chave que ficou com lápide e que repetir a destruição ou aplicar a união das lápides a apaga.
 *
 * <p>O estado de cada caso vai para {@code target/s2-output/shred-crash.md}.
 */
class ShredCrashIT {

  private static final Map<Step, String> ROWS = new TreeMap<>();

  /** Falha simulada; interrompe a destruição no ponto do passo. */
  static final class SimulatedCrash extends RuntimeException {
    private static final long serialVersionUID = 1L;

    SimulatedCrash() {
      super("simulated crash");
    }
  }

  private record State(boolean worm, boolean main, boolean log, boolean key) {
    String row() {
      return yes(worm) + " | " + yes(main) + " | " + yes(log) + " | " + yes(key);
    }
  }

  private static String yes(boolean value) {
    return value ? "sim" : "não";
  }

  private static State state(ShredFixture fx, UUID keyRef) throws SQLException {
    return new State(
        fx.wormTombstone(keyRef),
        fx.mainTombstone(keyRef),
        fx.logTombstone(keyRef),
        fx.keyPresent(keyRef));
  }

  @ParameterizedTest(name = "queda depois de {0}")
  @EnumSource(Step.class)
  void crashAfterEachStepNeverLeavesAKeyDestroyedWithoutTheWormTombstone(Step crashAt)
      throws SQLException {
    ShredFixture fx =
        ShredFixture.create(
            TrailDatabase.shared().newDatabase(), KeystoreDatabase.shared().newDatabase());
    Signers.Created repeated = fx.createSigner(1);
    Signers.Created united = fx.createSigner(2);
    Signers.Created untouched = fx.createSigner(3);
    KeyShredder crashing =
        fx.shredder(step -> {
          if (step == crashAt) {
            throw new SimulatedCrash();
          }
        });

    assertThatThrownBy(() -> crashing.destroy(repeated.keyRef(), Tombstone.Reason.PURGE))
        .isInstanceOf(SimulatedCrash.class);
    assertThatThrownBy(() -> crashing.destroy(united.keyRef(), Tombstone.Reason.PURGE))
        .isInstanceOf(SimulatedCrash.class);

    State after = state(fx, repeated.keyRef());
    assertThat(state(fx, united.keyRef())).isEqualTo(after);

    // A propriedade: chave fora do keystore implica lápide no WORM
    assertThat(!after.key() || after.worm()).isTrue();
    // E toda queda depois do primeiro passo deixa a lápide no WORM
    assertThat(after.worm()).isTrue();

    State expected =
        switch (crashAt) {
          case WORM_TOMBSTONE_WRITTEN -> new State(true, false, false, true);
          case MAIN_TOMBSTONE_WRITTEN -> new State(true, true, false, true);
          // A queda antes do COMMIT desfaz o DELETE e a lápide do tombstone_log juntos
          case KEYSTORE_BEFORE_COMMIT -> new State(true, true, false, true);
          case KEYSTORE_COMMITTED -> new State(true, true, true, false);
        };
    assertThat(after).isEqualTo(expected);

    String flagged;
    String byRepeat;
    String byUnion;
    if (after.key()) {
      // Estado intermediário admitido: lápide com a chave ainda no keystore. A verificação aponta.
      assertThat(fx.destroyedKeysStillInKeystore())
          .containsExactlyInAnyOrder(repeated.keyRef(), united.keyRef());
      flagged = "sim";

      fx.shredder().destroy(repeated.keyRef(), Tombstone.Reason.PURGE);
      assertThat(state(fx, repeated.keyRef())).isEqualTo(new State(true, true, true, false));
      byRepeat = "apaga; as três lápides ficam completas";

      assertThat(fx.reapplyUnion()).isEqualTo(1);
      State unitedAfter = state(fx, united.keyRef());
      assertThat(unitedAfter.key()).isFalse();
      assertThat(unitedAfter.log()).isTrue();
      byUnion =
          unitedAfter.main()
              ? "apaga e grava o tombstone_log"
              : "apaga e grava o tombstone_log; a lápide do principal continua faltando";
    } else {
      assertThat(fx.destroyedKeysStillInKeystore()).isEmpty();
      flagged = "não (nada pendente)";
      byRepeat = "nada a fazer";
      byUnion = "nada a fazer";
    }

    assertThat(fx.destroyedKeysStillInKeystore()).isEmpty();
    assertThatThrownBy(() -> fx.unwrapFresh(repeated.keyRef()))
        .isInstanceOf(SignerKeyUnavailableException.class);
    assertThatThrownBy(() -> fx.unwrapFresh(united.keyRef()))
        .isInstanceOf(SignerKeyUnavailableException.class);
    assertThat(fx.unwrapFresh(untouched.keyRef())).hasSize(32);

    ROWS.put(
        crashAt,
        "| "
            + crashAt
            + " | "
            + after.row()
            + " | "
            + flagged
            + " | "
            + byRepeat
            + " | "
            + byUnion
            + " |");
  }

  @AfterAll
  static void writeTable() throws IOException {
    List<String> lines = new ArrayList<>();
    lines.add(
        "| Queda depois de | Lápide no WORM | Lápide no principal | tombstone_log |"
            + " Chave no keystore | Invariante aponta | Repetir a destruição | Aplicar a união |");
    lines.add("|---|---|---|---|---|---|---|---|");
    lines.addAll(ROWS.values());
    Path dir = Path.of(System.getProperty("okei.spike.output", "target/s2-output"));
    Files.createDirectories(dir);
    Files.writeString(
        dir.resolve("shred-crash.md"), String.join("\n", lines) + "\n", StandardCharsets.UTF_8);
  }
}
