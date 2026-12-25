package io.github.okeimind.ops.internal.guard;

import static org.assertj.core.api.Assertions.assertThat;

import com.zaxxer.hikari.HikariDataSource;
import io.github.okeimind.db.MigratedPostgres;
import io.github.okeimind.ops.internal.jobs.SchedulerLocks;
import io.github.okeimind.shared.MutableClock;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import javax.sql.DataSource;
import net.javacrumbs.shedlock.core.LockProvider;
import net.javacrumbs.shedlock.spring.annotation.EnableSchedulerLock;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * A conferência agendada com o banco real, o papel {@code app_worker} e a trava da aplicação: roda
 * na subida e de novo a cada intervalo, uma instância por vez, e a falha não para o agendamento.
 */
@Testcontainers
class MainTriggerGuardJobIT {

  @Container private static final PostgreSQLContainer POSTGRES = MigratedPostgres.newContainer();

  private static MigratedPostgres database;
  private static HikariDataSource pool;

  @BeforeAll
  static void start() throws SQLException {
    database = MigratedPostgres.migrateAsManagedAdministrator(POSTGRES);
    pool = new HikariDataSource();
    pool.setJdbcUrl(POSTGRES.getJdbcUrl());
    pool.setUsername("app_worker");
    pool.setPassword(database.passwordOf("app_worker"));
    pool.setMaximumPoolSize(4);
  }

  @AfterAll
  static void stop() {
    if (pool != null) {
      pool.close();
    }
  }

  @AfterEach
  void restore() throws SQLException {
    asOwner("ENABLE");
  }

  private static void asOwner(String state) throws SQLException {
    try (Connection admin = database.admin();
        Statement statement = admin.createStatement()) {
      admin.setAutoCommit(false);
      statement.execute("SET LOCAL ROLE app_migrator");
      statement.execute(
          "ALTER TABLE public.control_run " + state + " TRIGGER control_run_database_time");
      admin.commit();
    }
  }

  /** As conexões da conferência, que podem esperar ou falhar. A trava usa o pool direto. */
  private static final class GuardConnections extends DelegatingDataSource {

    private final AtomicInteger opened = new AtomicInteger();
    private final AtomicBoolean failing = new AtomicBoolean();
    private final CountDownLatch gate;

    private GuardConnections(int waits) {
      super(pool);
      gate = new CountDownLatch(waits);
    }

    @Override
    public Connection getConnection() throws SQLException {
      opened.incrementAndGet();
      try {
        if (!gate.await(60, TimeUnit.SECONDS)) {
          throw new IllegalStateException("the gate was never opened");
        }
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException(e);
      }
      if (failing.get()) {
        throw new SQLException("connection refused by the test", "08001");
      }
      return super.getConnection();
    }
  }

  @EnableScheduling
  @EnableSchedulerLock(defaultLockAtMostFor = "PT10M")
  static class Scheduling {}

  private static final class Worker implements AutoCloseable {

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final AnnotationConfigApplicationContext context =
        new AnnotationConfigApplicationContext();

    private Worker(GuardConnections connections, String interval) {
      Clock clock = new MutableClock(Instant.parse("2026-12-24T10:00:00.123456Z"), ZoneOffset.UTC);
      context.getEnvironment().setActiveProfiles("worker");
      context
          .getEnvironment()
          .getPropertySources()
          .addFirst(
              new MapPropertySource("test", Map.of("okei.main-trigger-guard.interval", interval)));
      context.registerBean(Clock.class, () -> clock);
      context.registerBean(DataSource.class, () -> connections);
      context.registerBean(
          LockProvider.class,
          () -> SchedulerLocks.jdbc(pool, clock, registry, (task, delay) -> {}));
      context.registerBean(MeterRegistry.class, () -> registry);
      context.register(Scheduling.class, MainTriggerGuardConfiguration.class);
      context.refresh();
    }

    private void verify() {
      context.getBean(MainTriggerGuardJob.class).verify();
    }

    private boolean concluded() {
      return registry.find("okei.main.trigger.guard.last.success").gauge() != null;
    }

    private double findings() {
      return registry
          .get("okei.main.trigger.guard.findings")
          .tag("table", "control_run")
          .tag("item", "trigger")
          .gauge()
          .value();
    }

    private double failures() {
      return registry.get("okei.main.trigger.guard.failures").counter().count();
    }

    @Override
    public void close() {
      context.close();
    }
  }

  private static void await(BooleanSupplier condition) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
    while (!condition.getAsBoolean()) {
      assertThat(System.nanoTime()).as("prazo da espera").isLessThan(deadline);
      Thread.sleep(20);
    }
  }

  /** Conexões de uma rodada: uma por item. */
  private static final int PER_ROUND = 4;

  /** Com o intervalo de um dia, só a subida explica a primeira conferência. */
  @Test
  void theCheckRunsAtStartupWithTheRoleOfTheWorker() throws Exception {
    asOwner("DISABLE");
    GuardConnections connections = new GuardConnections(0);

    try (Worker worker = new Worker(connections, "PT24H")) {
      await(worker::concluded);

      assertThat(connections.opened).hasValue(PER_ROUND);
      assertThat(worker.findings()).isEqualTo(1);
      assertThat(worker.failures()).isZero();
    }
  }

  @Test
  void theNextRoundSeesWhatChangedAfterTheStart() throws Exception {
    try (Worker worker = new Worker(new GuardConnections(0), "PT0.2S")) {
      await(worker::concluded);
      assertThat(worker.findings()).isZero();

      asOwner("DISABLE");
      await(() -> worker.findings() == 1);

      asOwner("ENABLE");
      await(() -> worker.findings() == 0);
    }
  }

  /** Enquanto a primeira confere, a segunda não lê o catálogo; solta a trava, ela confere. */
  @Test
  void twoInstancesNeverCheckTogether() throws Exception {
    GuardConnections held = new GuardConnections(1);
    GuardConnections free = new GuardConnections(0);

    try (Worker first = new Worker(held, "PT24H")) {
      await(() -> held.opened.get() == 1);
      try (Worker second = new Worker(free, "PT24H")) {
        second.verify();
        assertThat(free.opened).as("a trava está com a primeira").hasValue(0);
        assertThat(second.concluded()).isFalse();

        held.gate.countDown();
        await(first::concluded);
        await(() -> {
          second.verify();
          return second.concluded();
        });
        assertThat(held.opened).hasValue(PER_ROUND);
      }
    } finally {
      held.gate.countDown();
    }
  }

  @Test
  void aFailureIsCountedKeepsTheWorkerUpAndTheNextRoundConcludes() throws Exception {
    GuardConnections connections = new GuardConnections(0);
    connections.failing.set(true);

    try (Worker worker = new Worker(connections, "PT0.2S")) {
      await(() -> worker.failures() >= 2);
      assertThat(worker.concluded()).isFalse();
      assertThat(worker.registry.find("okei.main.trigger.guard.findings").gauges()).isEmpty();
      assertThat(worker.context.isRunning()).isTrue();

      connections.failing.set(false);
      await(worker::concluded);
    }
  }
}
