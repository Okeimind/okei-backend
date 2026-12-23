package io.github.okeimind.audit.anchor;

import static io.github.okeimind.audit.anchor.AnchorRig.PRODUCTION;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.audit.anchor.Checkpointer.Outcome;
import io.github.okeimind.audit.anchor.Checkpointer.Restored;
import io.github.okeimind.audit.anchor.Checkpointer.Round;
import java.sql.SQLException;
import java.time.Duration;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Ordem e falhas: a WORM é lida antes de tudo, o objeto vai para a WORM antes do banco, e cada
 * falha da TSA ou da WORM deixa o estado que a rodada seguinte trata, sem linha no banco sem objeto
 * na WORM.
 */
@Testcontainers
class AnchorFailureIT {

  @Container
  private static final PostgreSQLContainer POSTGRES =
      io.github.okeimind.db.MigratedPostgres.newContainer();

  private static AnchorRig rig;
  private SwitchableWorm worm;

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
  void events() throws SQLException {
    rig.reset();
    worm = new SwitchableWorm(rig.worm);
    rig.worm = worm;
    rig.envelopeWithEvents(PRODUCTION, 2);
  }

  @Test
  void wormUnavailableOnTheFirstReadSpendsNoStamp() throws SQLException {
    worm.failReads = true;

    Round round = rig.checkpointer().run(PRODUCTION);

    assertThat(round.outcome()).isEqualTo(Outcome.WORM_UNAVAILABLE);
    assertThat(rig.productionTsa.requests()).isZero();
    assertThat(rig.ids(PRODUCTION)).isEmpty();
  }

  @Test
  void tsaUnavailableWritesNothingAndTheNextRoundUsesTheSameId() throws SQLException {
    rig.productionTsa.mode(AnchorTsa.Mode.UNAVAILABLE);

    Round round = rig.checkpointer().run(PRODUCTION);

    assertThat(round.outcome()).isEqualTo(Outcome.STAMP_UNAVAILABLE);
    assertThat(rig.productionTsa.requests()).isEqualTo(1);
    assertThat(rig.worm.list("checkpoints/")).isEmpty();
    assertThat(rig.ids(PRODUCTION)).isEmpty();

    rig.productionTsa.mode(AnchorTsa.Mode.NORMAL);
    rig.db.clock.advance(Duration.ofMinutes(1));
    Round next = rig.checkpointer().run(PRODUCTION);
    assertThat(next.outcome()).isEqualTo(Outcome.WRITTEN);
    assertThat(next.written().id()).isEqualTo(1);
    assertThat(rig.db.verify(PRODUCTION).passed()).isTrue();
  }

  /**
   * Falha permanente da TSA (recusa e carimbo que não confere): um pedido só na rodada, sem
   * repetir, e nada gravado.
   */
  @ParameterizedTest
  @EnumSource(
      value = AnchorTsa.Mode.class,
      names = {"REJECTED", "FOREIGN"})
  void permanentTsaFailureIsNotRepeatedAndWritesNothing(AnchorTsa.Mode mode) throws SQLException {
    rig.productionTsa.mode(mode);

    Round round = rig.checkpointer().run(PRODUCTION);

    assertThat(round.outcome()).isEqualTo(Outcome.STAMP_REFUSED);
    assertThat(rig.productionTsa.requests()).isEqualTo(1);
    assertThat(rig.worm.list("checkpoints/")).isEmpty();
    assertThat(rig.ids(PRODUCTION)).isEmpty();
  }

  /** Com a gravação na WORM recusada depois do carimbo, nada fica no banco. */
  @Test
  void wormWriteRefusedAfterTheStampLeavesNothingInTheDatabase() throws SQLException {
    worm.failWrites = true;

    Round round = rig.checkpointer().run(PRODUCTION);

    assertThat(round.outcome()).isEqualTo(Outcome.WORM_UNAVAILABLE);
    assertThat(rig.productionTsa.requests()).isEqualTo(1);
    assertThat(rig.ids(PRODUCTION)).isEmpty();
  }

  /** Queda depois do carimbo e antes da WORM: o carimbo se perde e o id segue livre. */
  @Test
  void crashAfterTheStampLosesItAndKeepsTheIdFree() throws SQLException {
    Checkpointer crashing =
        rig.checkpointer(
            new Checkpointer.Hooks(
                () -> {
                  throw new IllegalStateException("crash after the stamp");
                },
                () -> {}));
    assertThatThrownBy(() -> crashing.run(PRODUCTION)).hasMessage("crash after the stamp");
    assertThat(rig.worm.list("checkpoints/")).isEmpty();
    assertThat(rig.ids(PRODUCTION)).isEmpty();

    rig.db.clock.advance(Duration.ofMinutes(1));
    Round next = rig.checkpointer().run(PRODUCTION);
    assertThat(next.written().id()).isEqualTo(1);
    assertThat(rig.productionTsa.requests()).isEqualTo(2);
  }

  /**
   * Queda depois da WORM e antes do banco: o objeto fica sem a linha, e a rodada seguinte regrava a
   * linha a partir do objeto.
   */
  @Test
  void crashAfterTheWormLeavesTheObjectWithoutTheRowForTheNextRound() throws SQLException {
    Checkpointer crashing =
        rig.checkpointer(
            new Checkpointer.Hooks(
                () -> {},
                () -> {
                  throw new IllegalStateException("crash after the WORM write");
                }));
    assertThatThrownBy(() -> crashing.run(PRODUCTION)).hasMessage("crash after the WORM write");
    assertThat(rig.worm.list("checkpoints/production/")).hasSize(1);
    assertThat(rig.ids(PRODUCTION)).isEmpty();

    rig.db.clock.advance(Duration.ofMinutes(1));
    Round next = rig.checkpointer().run(PRODUCTION);
    assertThat(next.steps()).first().isEqualTo(new Restored(1));
    assertThat(rig.ids(PRODUCTION)).containsExactly(1L);
    assertThat(rig.db.verify(PRODUCTION).passed()).isTrue();
  }
}
