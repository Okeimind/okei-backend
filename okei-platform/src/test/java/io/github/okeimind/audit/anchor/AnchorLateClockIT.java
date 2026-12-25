package io.github.okeimind.audit.anchor;

import static io.github.okeimind.audit.anchor.AnchorRig.PRODUCTION;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.audit.AuditScope;
import io.github.okeimind.audit.anchor.Checkpointer.Outcome;
import io.github.okeimind.ops.internal.jobs.SchedulerLocks;
import io.github.okeimind.shared.WormPort;
import io.github.okeimind.shared.adapters.worm.SimulatedWorm;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import javax.sql.DataSource;
import net.javacrumbs.shedlock.core.ClockProvider;
import net.javacrumbs.shedlock.core.LockConfiguration;
import net.javacrumbs.shedlock.core.LockProvider;
import net.javacrumbs.shedlock.core.SimpleLock;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * O relógio do banco estava atrasado e foi corrigido com uma rodada do checkpoint em curso: a trava
 * dela vence, e outra instância roda junto. O estado gravado é posto pelo teste.
 */
@Testcontainers
class AnchorLateClockIT {

  @Container
  private static final PostgreSQLContainer POSTGRES =
      io.github.okeimind.db.MigratedPostgres.newContainer();

  private static AnchorRig rig;

  @BeforeAll
  static void start() throws SQLException {
    rig = AnchorRig.start(POSTGRES);
  }

  @AfterAll
  static void stop() {
    ClockProvider.setClock(Clock.systemUTC());
    if (rig != null) {
      rig.close();
    }
  }

  private static LockProvider instance(DataSource pool) {
    return SchedulerLocks.jdbc(
        pool, Clock.systemUTC(), new SimpleMeterRegistry(), (task, delay) -> {});
  }

  private static LockConfiguration lock() {
    return new LockConfiguration(
        ClockProvider.now(), AnchorJob.LOCK_NAME, Duration.ofMinutes(5), Duration.ZERO);
  }

  private static void theLockEndsEarly() {
    try (Connection admin = rig.adminDataSource().getConnection();
        Statement statement = admin.createStatement()) {
      assertThat(
              statement.executeUpdate(
                  "UPDATE public.shedlock SET lock_until = clock_timestamp() - interval '1 second'"
                      + " WHERE name = 'audit-anchor'"))
          .isEqualTo(1);
    } catch (SQLException e) {
      throw new IllegalStateException(e);
    }
  }

  /**
   * A outra rodada inteira cabe antes de a atrasada gravar ou, no pior caso, quando a atrasada já
   * listou a chave vazia e a gravação dela está a caminho.
   */
  @ParameterizedTest
  @CsvSource({"true, false", "true, true", "false, false", "false, true"})
  void twoRoundsTogetherHaltTheEnvironmentOnlyWhenBothFindTheKeyEmptyWithoutTheCondition(
      boolean conditional, boolean writeOnItsWay) throws SQLException {
    boolean halts = !conditional && writeOnItsWay;
    rig.reset();
    try (SimulatedWorm provider = SimulatedWorm.start(rig.db.clock)) {
      WormPort worm = conditional ? provider.conditional() : provider.unconditional();
      rig.worm = worm;
      AuditScope scope = rig.envelopeWithEvents(PRODUCTION, 2);
      DataSource firstPool = rig.workerPool(2);
      DataSource secondPool = rig.workerPool(2);
      List<Outcome> outcomes = new ArrayList<>();
      Checkpointer second = rig.checkpointer(secondPool, Checkpointer.Hooks.NONE);
      Runnable other =
          () -> {
            theLockEndsEarly();
            SimpleLock repeated = instance(secondPool).lock(lock()).orElseThrow();
            outcomes.add(second.run(PRODUCTION).outcome());
            repeated.unlock();
          };
      Checkpointer first =
          rig.checkpointer(
              firstPool,
              new Checkpointer.Hooks(
                  writeOnItsWay ? () -> provider.server.beforeNextWrite(other) : other, () -> {}));

      SimpleLock running = instance(firstPool).lock(lock()).orElseThrow();
      outcomes.add(first.run(PRODUCTION).outcome());
      running.unlock();
      assertThat(outcomes).containsExactly(Outcome.WRITTEN, Outcome.KEY_TAKEN);

      rig.append(scope, 1);
      rig.db.clock.advance(Duration.ofMinutes(5));
      SimpleLock next = instance(secondPool).lock(lock()).orElseThrow();
      assertThat(second.run(PRODUCTION).outcome())
          .isEqualTo(halts ? Outcome.HALTED : Outcome.WRITTEN);
      next.unlock();
      assertThat(worm.versions(CheckpointWorm.key(PRODUCTION, 1))).hasSize(halts ? 2 : 1);
      assertThat(rig.halts(PRODUCTION)).isEqualTo(halts ? List.of("extra_version 1") : List.of());
      assertThat(
              rig.registry
                  .get(AnchorMetrics.ALERTS)
                  .tags("alert", "anchor_extra_version", "environment", PRODUCTION)
                  .counter()
                  .count())
          .isEqualTo(halts ? 1 : 0);
    }
  }
}
