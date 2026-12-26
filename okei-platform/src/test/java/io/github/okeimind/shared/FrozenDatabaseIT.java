package io.github.okeimind.shared;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.zaxxer.hikari.HikariDataSource;
import io.github.okeimind.RoleProcesses;
import io.github.okeimind.db.KeystorePostgres;
import io.github.okeimind.db.MigratedPostgres;
import io.github.okeimind.ops.JobHandler;
import io.github.okeimind.ops.internal.jobs.Backoff;
import io.github.okeimind.ops.internal.jobs.JobPolling;
import io.github.okeimind.ops.internal.jobs.JobRunner;
import io.github.okeimind.ops.internal.jobs.JobStore;
import io.github.okeimind.tenancy.internal.JdbcTenantContext;
import io.github.okeimind.testing.FrozenContainers;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Os pools de todos os papéis com os dois bancos congelados ({@code docker pause}): a chamada em
 * curso volta no prazo de resposta do pool, a abertura de conexão volta no de login, e nenhuma
 * espera o banco. Com os bancos de volta, cada pool entrega o tamanho inteiro em conexões boas, e o
 * laço da fila segue, sem reiniciar nada. Os prazos esperados ficam escritos aqui.
 */
@Testcontainers
class FrozenDatabaseIT {

  /** Folga da máquina sobre cada prazo. */
  private static final Duration MARGIN = Duration.ofSeconds(4);

  /**
   * O que o driver espera pela resposta ao pedido de TLS. Depois disso ele tenta sem TLS, com o que
   * sobrou do prazo do TCP. Num pool com 5 s de TCP não sobra quase nada: conforme essa tentativa
   * abre ou não, a abertura acaba no prazo de login ou já aqui.
   */
  private static final Duration TLS_ANSWER = Duration.ofSeconds(5);

  private record Limits(Duration answer, Duration login) {

    Duration shortestOpening() {
      return login.compareTo(TLS_ANSWER) < 0 ? login : TLS_ANSWER;
    }
  }

  private static final Map<String, Limits> LIMITS =
      Map.of(
          "api main", limits(15, 3),
          "api rate limiter", limits(1, 1),
          "api keystore", limits(5, 3),
          "worker main", limits(40, 6),
          "worker keystore", limits(5, 3),
          "worker keystore maintenance", limits(40, 6),
          "seal main", limits(15, 3),
          "seal keystore", limits(5, 3),
          "validator main", limits(5, 3),
          "ops main", limits(90, 6));

  /** A espera por conexão mais uma conferência. */
  private static final Map<String, Duration> LONGEST_BORROW =
      Map.of(
          "api main", Duration.ofSeconds(3),
          "api rate limiter", Duration.ofMillis(500),
          "api keystore", Duration.ofSeconds(3),
          "worker main", Duration.ofSeconds(6),
          "worker keystore", Duration.ofSeconds(3),
          "worker keystore maintenance", Duration.ofSeconds(6),
          "seal main", Duration.ofSeconds(6),
          "seal keystore", Duration.ofSeconds(3),
          "validator main", Duration.ofSeconds(3),
          "ops main", Duration.ofSeconds(11));

  @Container private static final PostgreSQLContainer MAIN = MigratedPostgres.newContainer();
  @Container private static final PostgreSQLContainer KEYSTORE = KeystorePostgres.newContainer();

  private static final List<ConfigurableApplicationContext> PROCESSES = new ArrayList<>();
  private static final Map<String, HikariDataSource> POOLS = new LinkedHashMap<>();

  @BeforeAll
  static void startEveryRole() throws SQLException {
    RoleProcesses roles =
        new RoleProcesses(MigratedPostgres.migrate(MAIN), KeystorePostgres.migrate(KEYSTORE));
    for (String role : RoleProcesses.MAIN_ROLES.keySet()) {
      ConfigurableApplicationContext process = roles.start(role);
      PROCESSES.add(process);
      RolePools.of(process).forEach((name, pool) -> POOLS.put(role + " " + name, pool));
    }
    assertThat(POOLS).containsOnlyKeys(LIMITS.keySet());
  }

  @AfterAll
  static void stopEveryRole() {
    PROCESSES.forEach(ConfigurableApplicationContext::close);
  }

  @Test
  void callsReturnWithinTheTimeoutsAndEveryPoolRecovers() throws Exception {
    Map<String, CompletableFuture<Duration>> calls = new LinkedHashMap<>();
    Map<String, CompletableFuture<Duration>> openings = new LinkedHashMap<>();
    Map<String, Connection> held = new LinkedHashMap<>();
    try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        JobLoop loop = new JobLoop(POOLS.get("worker main"))) {
      for (Map.Entry<String, HikariDataSource> pool : POOLS.entrySet()) {
        Connection connection = pool.getValue().getConnection();
        select(connection);
        held.put(pool.getKey(), connection);
      }
      loop.awaitRound(Duration.ofSeconds(10));
      try (FrozenContainers frozen = FrozenContainers.freeze(MAIN, KEYSTORE)) {
        POOLS.forEach((name, pool) -> {
          calls.put(
              name,
              CompletableFuture.supplyAsync(() -> failure(() -> select(held.get(name))), executor));
          openings.put(
              name, CompletableFuture.supplyAsync(() -> failure(() -> open(pool)), executor));
        });
        for (String name : POOLS.keySet()) {
          Limits limits = LIMITS.get(name);
          assertThat(openings.get(name).get(110, TimeUnit.SECONDS))
              .as("abertura no pool " + name)
              .isBetween(limits.shortestOpening().minusMillis(500), limits.login().plus(MARGIN));
          assertThat(calls.get(name).get(110, TimeUnit.SECONDS))
              .as("chamada no pool " + name)
              .isBetween(limits.answer().minusMillis(500), limits.answer().plus(MARGIN));
        }
        // O laço voltou a cada prazo de resposta, com o banco ainda parado.
        assertThat(loop.failures()).isGreaterThanOrEqualTo(1);
      }
      for (Connection connection : held.values()) {
        connection.close();
      }

      for (Map.Entry<String, HikariDataSource> pool : POOLS.entrySet()) {
        everyConnectionWorks(pool.getKey(), pool.getValue());
      }
      loop.awaitRound(LIMITS.get("worker main").answer().plus(MARGIN));
    }
  }

  /**
   * O pool confere a conexão parada há mais de meio segundo antes de a entregar. Com o banco
   * congelado, a conferência não estica a espera: cada empréstimo falha na espera do pool mais, no
   * pior caso, uma conferência.
   */
  @Test
  void idleConnectionOfAFrozenDatabaseDoesNotStretchTheWait() throws Exception {
    for (HikariDataSource pool : POOLS.values()) {
      borrow(pool).close();
    }
    TimeUnit.MILLISECONDS.sleep(700);
    Map<String, CompletableFuture<Duration>> borrowings = new LinkedHashMap<>();
    try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
      try (FrozenContainers frozen = FrozenContainers.freeze(MAIN, KEYSTORE)) {
        POOLS.forEach((name, pool) ->
            borrowings.put(
                name,
                CompletableFuture.supplyAsync(
                    () -> failure(() -> pool.getConnection().close()), executor)));
        Map<String, Duration> measured = new LinkedHashMap<>();
        for (Map.Entry<String, CompletableFuture<Duration>> borrowing : borrowings.entrySet()) {
          measured.put(borrowing.getKey(), borrowing.getValue().get(30, TimeUnit.SECONDS));
        }
        System.out.println("espera com a conexão parada e o banco congelado: " + measured);
        measured.forEach((name, elapsed) ->
            assertThat(elapsed)
                .as("espera no pool " + name)
                .isLessThan(LONGEST_BORROW.get(name).plusMillis(1_500)));
      }
      for (Map.Entry<String, HikariDataSource> pool : POOLS.entrySet()) {
        everyConnectionWorks(pool.getKey(), pool.getValue());
      }
    }
  }

  private static Limits limits(int answer, int login) {
    return new Limits(Duration.ofSeconds(answer), Duration.ofSeconds(login));
  }

  /** Empresta todas ao mesmo tempo: a conexão quebrada que ficou no pool aparece aqui. */
  private static void everyConnectionWorks(String name, HikariDataSource pool) throws SQLException {
    List<Connection> borrowed = new ArrayList<>();
    try {
      for (int i = 0; i < pool.getMaximumPoolSize(); i++) {
        Connection connection = borrow(pool);
        borrowed.add(connection);
        assertThat(select(connection)).as("conexão do pool " + name).isEqualTo(1);
      }
    } finally {
      for (Connection connection : borrowed) {
        connection.close();
      }
    }
  }

  /** O pool leva um instante para abrir as novas, mais que a espera curta do limitador. */
  private static Connection borrow(HikariDataSource pool) throws SQLException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
    while (true) {
      try {
        return pool.getConnection();
      } catch (SQLException e) {
        if (System.nanoTime() > deadline) {
          throw e;
        }
      }
    }
  }

  private static int select(Connection connection) throws SQLException {
    try (Statement statement = connection.createStatement();
        ResultSet row = statement.executeQuery("SELECT 1")) {
      row.next();
      return row.getInt(1);
    }
  }

  /** Conexão nova com a URL e as propriedades do pool, como o próprio pool abre. */
  private static void open(HikariDataSource pool) throws SQLException {
    Properties properties = new Properties();
    pool.getDataSourceProperties()
        .forEach((name, value) -> properties.setProperty(name.toString(), value.toString()));
    properties.setProperty("user", pool.getUsername());
    properties.setProperty("password", pool.getPassword());
    DriverManager.getConnection(pool.getJdbcUrl(), properties).close();
  }

  @FunctionalInterface
  private interface DatabaseCall {
    void run() throws SQLException;
  }

  private static Duration failure(DatabaseCall call) {
    long started = System.nanoTime();
    Throwable thrown = catchThrowable(call::run);
    assertThat(thrown).isInstanceOf(SQLException.class);
    return Duration.ofNanos(System.nanoTime() - started);
  }

  /** O laço real da fila sobre o pool do worker, com um tratador que nunca recebe job. */
  private static final class JobLoop implements AutoCloseable {
    private final RoundCounter rounds;
    private final JobPolling polling;

    JobLoop(HikariDataSource worker) {
      rounds = new RoundCounter(worker);
      JobRunner runner =
          new JobRunner(
              new JobStore(rounds),
              new JdbcTenantContext(worker, new DataSourceTransactionManager(worker)),
              List.of(idle()),
              Clock.systemUTC(),
              new Backoff(Duration.ofSeconds(10), Duration.ofHours(1), 0.0, () -> 0.0),
              10,
              Duration.ofMinutes(5));
      polling =
          new JobPolling(
              runner, Duration.ofMillis(200), Duration.ofSeconds(1), Duration.ofMillis(200));
      polling.start();
    }

    private static JobHandler idle() {
      return new JobHandler() {
        @Override
        public String type() {
          return "test.never-enqueued";
        }

        @Override
        public void handle(io.github.okeimind.ops.Job job) {
          throw new IllegalStateException("no job of this type exists");
        }
      };
    }

    /** Espera uma reivindicação que começou depois da chamada terminar bem. */
    void awaitRound(Duration limit) throws InterruptedException {
      long before = rounds.succeeded();
      long deadline = System.nanoTime() + limit.toNanos();
      while (rounds.succeeded() < before + 2) {
        assertThat(System.nanoTime()).as("o laço da fila parou").isLessThan(deadline);
        TimeUnit.MILLISECONDS.sleep(50);
      }
    }

    long failures() {
      return rounds.failed();
    }

    @Override
    public void close() {
      polling.stop();
    }
  }
}
