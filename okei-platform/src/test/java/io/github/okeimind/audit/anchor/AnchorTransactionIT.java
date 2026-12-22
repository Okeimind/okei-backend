package io.github.okeimind.audit.anchor;

import static io.github.okeimind.audit.anchor.AnchorRig.PRODUCTION;
import static org.assertj.core.api.Assertions.assertThat;

import com.zaxxer.hikari.HikariDataSource;
import io.github.okeimind.audit.anchor.Checkpointer.Outcome;
import io.github.okeimind.audit.anchor.Checkpointer.Round;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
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
 * Nenhuma transação do banco fica aberta, e nenhuma conexão fica reservada, durante o pedido do
 * carimbo e durante a escrita na WORM: com a TSA lenta (ou a WORM lenta) e um pool de uma conexão,
 * o {@code pg_stat_activity} não mostra a sessão do job em transação, e outra thread pega a única
 * conexão do pool. A duração da chamada é registrada, sem critério.
 */
@Testcontainers
class AnchorTransactionIT {

  /** Sessões do app_worker em transação: ociosas em transação ou ativas com transação aberta. */
  private static final String WORKER_IN_TRANSACTION =
      "SELECT count(*) FROM pg_catalog.pg_stat_activity WHERE usename = 'app_worker'"
          + " AND (state = 'idle in transaction' OR state = 'idle in transaction (aborted)'"
          + " OR (state = 'active' AND xact_start IS NOT NULL))";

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
  void events() throws SQLException {
    rig.reset();
    rig.envelopeWithEvents(PRODUCTION, 2);
  }

  @Test
  void slowTsaHoldsNoTransactionAndNoConnection() throws Exception {
    HikariDataSource single = rig.workerPool(1);
    Checkpointer checkpointer = rig.checkpointer(single, Checkpointer.Hooks.NONE);
    rig.productionTsa.slow(1);

    long start = System.nanoTime();
    Future<Round> round = executor.submit(() -> checkpointer.run(PRODUCTION));
    assertThat(rig.productionTsa.awaitArrived()).isTrue();

    List<String> observed;
    try {
      observed = observeWhilePending(single);
    } finally {
      rig.productionTsa.release();
    }
    assertThat(observed).containsExactly("in_transaction=0", "other_thread_connection=ok");
    Round finished = round.get(30, TimeUnit.SECONDS);
    long millis = (System.nanoTime() - start) / 1_000_000;
    assertThat(finished.outcome()).isEqualTo(Outcome.WRITTEN);
    System.out.printf("anchor slow tsa: round_ms=%d%n", millis);
  }

  @Test
  void slowWormWriteHoldsNoTransactionAndNoConnection() throws Exception {
    HikariDataSource single = rig.workerPool(1);
    SwitchableWorm slow = new SwitchableWorm(rig.worm);
    rig.worm = slow;
    Checkpointer checkpointer = rig.checkpointer(single, Checkpointer.Hooks.NONE);
    slow.holdNextWrite();

    Future<Round> round = executor.submit(() -> checkpointer.run(PRODUCTION));
    assertThat(slow.awaitWrite()).isTrue();

    List<String> observed;
    try {
      observed = observeWhilePending(single);
    } finally {
      slow.release();
    }
    assertThat(observed).containsExactly("in_transaction=0", "other_thread_connection=ok");
    assertThat(round.get(30, TimeUnit.SECONDS).outcome()).isEqualTo(Outcome.WRITTEN);
  }

  /**
   * Com a chamada externa pendente: as sessões do app_worker em transação, vistas pelo
   * administrador, e se outra thread pega a única conexão do pool em até 2 segundos.
   */
  private List<String> observeWhilePending(HikariDataSource single) throws Exception {
    List<String> observed = new ArrayList<>();
    try (Connection admin = rig.db.database.admin();
        Statement statement = admin.createStatement();
        ResultSet row = statement.executeQuery(WORKER_IN_TRANSACTION)) {
      row.next();
      observed.add("in_transaction=" + row.getInt(1));
    }
    single.setConnectionTimeout(2_000);
    Future<String> other =
        executor.submit(() -> {
          try (Connection connection = single.getConnection();
              Statement statement = connection.createStatement();
              ResultSet row = statement.executeQuery("SELECT 1")) {
            row.next();
            return "other_thread_connection=ok";
          } catch (SQLException e) {
            return "other_thread_connection=" + e.getSQLState();
          }
        });
    observed.add(other.get(10, TimeUnit.SECONDS));
    return observed;
  }
}
