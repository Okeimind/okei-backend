package io.github.okeimind.db;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Os prazos que o servidor dá a cada papel de runtime do banco principal, no catálogo e numa
 * conexão de verdade, e o que acontece quando eles vencem. As migrações rodam com um administrador
 * sem superusuário. Os valores ficam escritos aqui.
 */
@Testcontainers
class RoleTimeoutsIT {

  private static final Map<String, Set<String>> SETTINGS =
      Map.of(
          "app_api", settings("10s"),
          "app_worker", settings("30s"),
          "app_seal", settings("10s"),
          "app_validator", settings("2s"),
          "app_ops", settings("60s"));

  @Container private static final PostgreSQLContainer POSTGRES = MigratedPostgres.newContainer();

  private static MigratedPostgres database;

  @BeforeAll
  static void migrate() throws SQLException {
    try (Connection superuser = POSTGRES.createConnection("");
        Statement statement = superuser.createStatement()) {
      statement.execute("CREATE ROLE other_application LOGIN");
      statement.execute("ALTER ROLE other_application SET statement_timeout = '7min'");
    }
    database = MigratedPostgres.migrateAsManagedAdministrator(POSTGRES);
  }

  private static Set<String> settings(String statementTimeout) {
    return Set.of(
        "statement_timeout=" + statementTimeout, "idle_in_transaction_session_timeout=30s");
  }

  /** O catálogo inteiro: nenhum outro papel ganha ajuste, e nenhum vale só num banco. */
  @Test
  void catalogHasExactlyTheTimeoutsOfTheRuntimeRoles() throws SQLException {
    Map<String, Set<String>> found = new TreeMap<>();
    try (Connection admin = database.admin();
        Statement statement = admin.createStatement();
        ResultSet row =
            statement.executeQuery(
                "SELECT r.rolname, s.setdatabase, unnest(s.setconfig) FROM pg_db_role_setting s"
                    + " JOIN pg_roles r ON r.oid = s.setrole")) {
      while (row.next()) {
        assertThat(row.getLong(2)).as(row.getString(1)).isZero();
        found.computeIfAbsent(row.getString(1), role -> new TreeSet<>()).add(row.getString(3));
      }
    }

    assertThat(found.remove("other_application")).containsExactly("statement_timeout=7min");
    assertThat(found).isEqualTo(SETTINGS);
  }

  @ParameterizedTest
  @CsvSource({
    "app_api, 10s",
    "app_worker, 30s",
    "app_seal, 10s",
    "app_validator, 2s",
    "app_ops, 1min"
  })
  void connectionOfTheRoleGetsBothTimeouts(String role, String statementTimeout)
      throws SQLException {
    try (Connection connection = database.connectAs(role)) {
      assertThat(show(connection, "statement_timeout")).isEqualTo(statementTimeout);
      assertThat(show(connection, "idle_in_transaction_session_timeout")).isEqualTo("30s");
    }
  }

  @Test
  void statementLongerThanTheTimeoutIsCancelled() throws SQLException {
    try (Connection connection = database.connectAs("app_validator");
        Statement statement = connection.createStatement()) {
      assertThatExceptionOfType(SQLException.class)
          .isThrownBy(() -> statement.execute("SELECT pg_sleep(20)"))
          .extracting(SQLException::getSQLState)
          .isEqualTo("57014");
      // A sessão continua boa: só o comando caiu.
      assertThat(show(connection, "statement_timeout")).isEqualTo("2s");
    }
  }

  /** O cliente congelado com uma transação aberta perde a sessão, e a trava dele é solta. */
  @Test
  void idleTransactionLosesTheSessionAndTheLock() throws Exception {
    try (Connection frozen = database.connectAs("app_seal");
        Connection other = database.connectAs("app_api")) {
      frozen.setAutoCommit(false);
      try (Statement statement = frozen.createStatement()) {
        statement.execute("SELECT pg_advisory_xact_lock(121)");
      }
      assertThat(tryLock(other)).isFalse();

      long end = System.nanoTime() + 60_000_000_000L;
      boolean released = false;
      while (!released && System.nanoTime() < end) {
        Thread.sleep(500);
        released = tryLock(other);
      }

      assertThat(released).isTrue();
      assertThatExceptionOfType(SQLException.class)
          .isThrownBy(() -> show(frozen, "statement_timeout"))
          .extracting(SQLException::getSQLState)
          .isEqualTo("25P03");
    }
  }

  /** O padrão do papel entra quando a sessão abre: por isso a migração vem antes dos processos. */
  @Test
  void sessionOpenedBeforeTheChangeKeepsTheOldValue() throws SQLException {
    try (Connection before = database.connectAs("app_ops");
        Connection admin = database.admin();
        Statement change = admin.createStatement()) {
      change.execute("ALTER ROLE app_ops SET statement_timeout = '61s'");
      try (Connection after = database.connectAs("app_ops")) {
        assertThat(show(before, "statement_timeout")).isEqualTo("1min");
        assertThat(show(after, "statement_timeout")).isEqualTo("61s");
      } finally {
        change.execute("ALTER ROLE app_ops SET statement_timeout = '60s'");
      }
    }
  }

  private static boolean tryLock(Connection connection) throws SQLException {
    try (Statement statement = connection.createStatement();
        ResultSet row = statement.executeQuery("SELECT pg_try_advisory_xact_lock(121)")) {
      row.next();
      return row.getBoolean(1);
    }
  }

  private static String show(Connection connection, String parameter) throws SQLException {
    if (!List.of("statement_timeout", "idle_in_transaction_session_timeout").contains(parameter)) {
      throw new IllegalArgumentException(parameter);
    }
    try (Statement statement = connection.createStatement();
        ResultSet row = statement.executeQuery("SHOW " + parameter)) {
      row.next();
      return row.getString(1);
    }
  }
}
