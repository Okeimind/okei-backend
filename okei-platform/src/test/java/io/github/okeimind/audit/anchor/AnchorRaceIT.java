package io.github.okeimind.audit.anchor;

import static io.github.okeimind.audit.anchor.AnchorRig.PRODUCTION;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.audit.AuditScope;
import io.github.okeimind.audit.anchor.Checkpointer.Outcome;
import io.github.okeimind.audit.anchor.Checkpointer.Round;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Concorrência com a trava vencida: duas rodadas do mesmo ambiente, em duas instâncias e sem o
 * ShedLock entre elas, disputam o mesmo id durante uma TSA lenta. A escrita condicional deixa uma
 * só gravar a chave; a outra não grava linha, e a rodada seguinte dela lê o anterior da WORM e
 * segue.
 */
@Testcontainers
class AnchorRaceIT {

  @Container
  private static final PostgreSQLContainer POSTGRES =
      io.github.okeimind.db.MigratedPostgres.newContainer();

  private static AnchorRig rig;
  private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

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
  void reset() throws SQLException {
    rig.reset();
  }

  @Test
  void twoRoundsRacingForTheSameIdWriteOnceAndTheLoserGoesOnFromTheWorm() throws Exception {
    AuditScope scope = rig.envelopeWithEvents(PRODUCTION, 2);
    Checkpointer first = rig.checkpointer(rig.workerPool(2), Checkpointer.Hooks.NONE);
    Checkpointer second = rig.checkpointer(rig.workerPool(2), Checkpointer.Hooks.NONE);
    rig.productionTsa.slow(2);

    Future<Round> one = executor.submit(() -> first.run(PRODUCTION));
    Future<Round> two = executor.submit(() -> second.run(PRODUCTION));
    assertThat(rig.productionTsa.awaitArrived()).isTrue();
    rig.productionTsa.release();
    List<Round> rounds = List.of(one.get(30, TimeUnit.SECONDS), two.get(30, TimeUnit.SECONDS));

    assertThat(rounds)
        .extracting(Round::outcome)
        .containsExactlyInAnyOrder(Outcome.WRITTEN, Outcome.KEY_TAKEN);
    Checkpointer loser = rounds.get(0).outcome() == Outcome.KEY_TAKEN ? first : second;
    assertThat(rig.ids(PRODUCTION)).containsExactly(1L);

    rig.append(scope, 1);
    rig.db.clock.advance(Duration.ofMinutes(5));
    Round next = loser.run(PRODUCTION);
    assertThat(next.outcome()).isEqualTo(Outcome.WRITTEN);
    assertThat(next.written().id()).isEqualTo(2);
    assertThat(next.steps()).hasSize(1);

    assertThat(rig.ids(PRODUCTION)).containsExactly(1L, 2L);
    for (long id = 1; id <= 2; id++) {
      String key = CheckpointWorm.key(PRODUCTION, id);
      assertThat(rig.worm.versions(key)).containsExactly("1");
      assertThat(
              CheckpointObject.matches(
                  rig.row(PRODUCTION, id).orElseThrow(), key, "1", rig.wormObject(PRODUCTION, id)))
          .isTrue();
    }
    assertThat(rig.halts(PRODUCTION)).isEmpty();
    assertThat(rig.db.verify(PRODUCTION).passed()).isTrue();
  }
}
