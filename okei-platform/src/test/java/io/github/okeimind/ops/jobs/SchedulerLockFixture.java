package io.github.okeimind.ops.jobs;

import static org.assertj.core.api.Assertions.assertThat;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.github.okeimind.db.MigratedPostgres;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import net.javacrumbs.shedlock.core.ClockProvider;
import net.javacrumbs.shedlock.core.LockConfiguration;

/**
 * Estado gravado da {@code shedlock}. O relógio do banco não muda no teste: o administrador põe na
 * linha o prazo que um relógio adiantado ou atrasado teria gravado.
 */
final class SchedulerLockFixture {

  /** Os instantes da linha e quem a gravou. */
  record Row(Instant lockedAt, Instant lockUntil, String lockedBy) {}

  private final MigratedPostgres database;

  SchedulerLockFixture(MigratedPostgres database) {
    this.database = database;
  }

  /** Conexões do {@code app_worker} com a sessão no fuso dado. */
  HikariDataSource pool(String timeZone) throws SQLException {
    HikariConfig config = new HikariConfig();
    config.setJdbcUrl(database.container().getJdbcUrl());
    config.setUsername("app_worker");
    config.setPassword(database.passwordOf("app_worker"));
    config.setMaximumPoolSize(3);
    config.setConnectionInitSql("SET TIME ZONE '" + timeZone + "'");
    return new HikariDataSource(config);
  }

  static LockConfiguration task(String name, Duration lockAtMostFor) {
    return new LockConfiguration(ClockProvider.now(), name, lockAtMostFor, Duration.ZERO);
  }

  /**
   * O prazo da trava passa a ser a hora do banco mais {@code fromNow}, criando a linha se falta.
   */
  void until(String task, Duration fromNow) throws SQLException {
    try (Connection admin = database.admin();
        PreparedStatement statement =
            admin.prepareStatement(
                "INSERT INTO public.shedlock (name, lock_until, locked_at, locked_by)"
                    + " VALUES (?, clock_timestamp() + ? * interval '1 millisecond',"
                    + " clock_timestamp(), 'another-instance')"
                    + " ON CONFLICT (name) DO UPDATE SET lock_until = EXCLUDED.lock_until")) {
      statement.setString(1, task);
      statement.setLong(2, fromNow.toMillis());
      statement.executeUpdate();
    }
  }

  /** Põe na trava o dono dado, como se a instância que a tomou o tivesse. */
  void ownedBy(String task, String owner) throws SQLException {
    try (Connection admin = database.admin();
        PreparedStatement statement =
            admin.prepareStatement("UPDATE public.shedlock SET locked_by = ? WHERE name = ?")) {
      statement.setString(1, owner);
      statement.setString(2, task);
      assertThat(statement.executeUpdate()).isEqualTo(1);
    }
  }

  Row row(String task) throws SQLException {
    try (Connection admin = database.admin();
        PreparedStatement statement =
            admin.prepareStatement(
                "SELECT locked_at, lock_until, locked_by FROM public.shedlock WHERE name = ?")) {
      statement.setString(1, task);
      try (ResultSet result = statement.executeQuery()) {
        assertThat(result.next()).as("linha da trava " + task).isTrue();
        return new Row(
            result.getObject(1, OffsetDateTime.class).toInstant(),
            result.getObject(2, OffsetDateTime.class).toInstant(),
            result.getString(3));
      }
    }
  }

  Instant now() throws SQLException {
    try (Connection admin = database.admin();
        Statement statement = admin.createStatement();
        ResultSet result = statement.executeQuery("SELECT clock_timestamp()")) {
      assertThat(result.next()).isTrue();
      return result.getObject(1, OffsetDateTime.class).toInstant();
    }
  }
}
