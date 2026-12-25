package io.github.okeimind.ops.jobs;

import static org.assertj.core.api.Assertions.assertThat;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.github.okeimind.db.MigratedPostgres;
import io.github.okeimind.ops.internal.jobs.SchedulerLocks;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import net.javacrumbs.shedlock.core.ClockProvider;
import net.javacrumbs.shedlock.core.LockConfiguration;
import net.javacrumbs.shedlock.core.LockProvider;
import net.javacrumbs.shedlock.core.SimpleLock;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Trava das tarefas recorrentes pela hora do banco, com o relógio da aplicação 30 dias à frente e
 * 30 dias atrás. As duas instâncias conectam como {@code app_worker}, cada uma com a sessão num
 * fuso diferente, nenhum deles UTC.
 */
@Testcontainers
class SchedulerLocksDbTimeIT {

  private static final Duration TERM = Duration.ofMinutes(10);
  private static final Duration SHORT_TERM = Duration.ofSeconds(1);

  @Container private static final PostgreSQLContainer POSTGRES = MigratedPostgres.newContainer();

  private static MigratedPostgres database;
  private static HikariDataSource firstPool;
  private static HikariDataSource secondPool;

  /** Os instantes que a trava gravou. */
  private record LockRow(Instant lockedAt, Instant lockUntil) {}

  @BeforeAll
  static void start() throws SQLException {
    database = MigratedPostgres.migrate(POSTGRES);
    firstPool = pool("America/Sao_Paulo");
    secondPool = pool("Asia/Tokyo");
  }

  @AfterAll
  static void stop() {
    if (firstPool != null) {
      firstPool.close();
    }
    if (secondPool != null) {
      secondPool.close();
    }
  }

  @AfterEach
  void restoreTheLibraryClock() {
    ClockProvider.setClock(Clock.systemUTC());
  }

  @ParameterizedTest
  @ValueSource(ints = {30, -30})
  void theLockIsWrittenWithTheDatabaseTime(int days) throws SQLException {
    Clock application = applicationClock(days);
    LockProvider first =
        SchedulerLocks.jdbc(firstPool, application, new SimpleMeterRegistry(), (task, delay) -> {});
    LockProvider second =
        SchedulerLocks.jdbc(
            secondPool, application, new SimpleMeterRegistry(), (task, delay) -> {});
    String task = "test-" + UUID.randomUUID();

    Instant before = databaseNow();
    Optional<SimpleLock> lock = first.lock(configuration(task, TERM, Duration.ZERO));
    Instant after = databaseNow();

    assertThat(lock).isPresent();
    LockRow taken = row(task);
    assertThat(taken.lockedAt()).isBetween(before, after);
    assertThat(taken.lockUntil()).isEqualTo(taken.lockedAt().plus(TERM));
    assertThat(second.lock(configuration(task, TERM, Duration.ZERO))).isEmpty();

    Instant beforeRelease = databaseNow();
    lock.orElseThrow().unlock();
    assertThat(row(task).lockUntil()).isBetween(beforeRelease, databaseNow());
    assertThat(second.lock(configuration(task, TERM, Duration.ZERO))).isPresent();
  }

  @ParameterizedTest
  @ValueSource(ints = {30, -30})
  void theMinimumTermIsCountedFromTheDatabaseTime(int days) throws SQLException {
    Clock application = applicationClock(days);
    LockProvider first =
        SchedulerLocks.jdbc(firstPool, application, new SimpleMeterRegistry(), (task, delay) -> {});
    LockProvider second =
        SchedulerLocks.jdbc(
            secondPool, application, new SimpleMeterRegistry(), (task, delay) -> {});
    String task = "test-" + UUID.randomUUID();

    first.lock(configuration(task, TERM.multipliedBy(2), TERM)).orElseThrow().unlock();

    LockRow released = row(task);
    assertThat(released.lockUntil()).isEqualTo(released.lockedAt().plus(TERM));
    assertThat(second.lock(configuration(task, TERM, Duration.ZERO))).isEmpty();
  }

  /** A primeira instância some sem soltar a trava; o prazo vence na hora do banco. */
  @ParameterizedTest
  @ValueSource(ints = {30, -30})
  void anotherInstanceTakesTheLockWhenTheTermEndsInTheDatabase(int days) throws Exception {
    Clock application = applicationClock(days);
    LockProvider first =
        SchedulerLocks.jdbc(firstPool, application, new SimpleMeterRegistry(), (task, delay) -> {});
    LockProvider second =
        SchedulerLocks.jdbc(
            secondPool, application, new SimpleMeterRegistry(), (task, delay) -> {});
    String task = "test-" + UUID.randomUUID();
    assertThat(first.lock(configuration(task, SHORT_TERM, Duration.ZERO))).isPresent();
    Instant expires = row(task).lockUntil();

    Optional<SimpleLock> lock = Optional.empty();
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
    while (lock.isEmpty() && System.nanoTime() < deadline) {
      lock = second.lock(configuration(task, TERM, Duration.ZERO));
      if (lock.isEmpty()) {
        Thread.sleep(50);
      }
    }

    assertThat(lock).isPresent();
    assertThat(row(task).lockedAt())
        .isBetween(expires, databaseNow())
        .isBefore(expires.plusSeconds(30));
  }

  private static LockConfiguration configuration(
      String name, Duration lockAtMostFor, Duration lockAtLeastFor) {
    return new LockConfiguration(ClockProvider.now(), name, lockAtMostFor, lockAtLeastFor);
  }

  private static Clock applicationClock(int days) throws SQLException {
    return new MutableClock(databaseNow().plus(Duration.ofDays(days)));
  }

  private static HikariDataSource pool(String timeZone) throws SQLException {
    HikariConfig config = new HikariConfig();
    config.setJdbcUrl(POSTGRES.getJdbcUrl());
    config.setUsername("app_worker");
    config.setPassword(database.passwordOf("app_worker"));
    config.setMaximumPoolSize(2);
    config.setConnectionInitSql("SET TIME ZONE '" + timeZone + "'");
    return new HikariDataSource(config);
  }

  private static Instant databaseNow() throws SQLException {
    try (Connection admin = database.admin();
        Statement statement = admin.createStatement();
        ResultSet result = statement.executeQuery("SELECT clock_timestamp()")) {
      assertThat(result.next()).isTrue();
      return result.getObject(1, OffsetDateTime.class).toInstant();
    }
  }

  private static LockRow row(String task) throws SQLException {
    try (Connection admin = database.admin();
        PreparedStatement statement =
            admin.prepareStatement(
                "SELECT locked_at, lock_until FROM public.shedlock WHERE name = ?")) {
      statement.setString(1, task);
      try (ResultSet result = statement.executeQuery()) {
        assertThat(result.next()).isTrue();
        return new LockRow(
            result.getObject(1, OffsetDateTime.class).toInstant(),
            result.getObject(2, OffsetDateTime.class).toInstant());
      }
    }
  }
}
