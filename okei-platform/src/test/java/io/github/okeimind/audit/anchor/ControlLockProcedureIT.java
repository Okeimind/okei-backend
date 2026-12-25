package io.github.okeimind.audit.anchor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.db.MigratedPostgres;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.List;
import java.util.regex.Pattern;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Os comandos do guia que cortam uma trava com o prazo no futuro. O texto sai do próprio {@code
 * docs/dev/anchor.md} e roda com o {@code app_worker}, numa sessão fora de UTC.
 */
@Testcontainers
class ControlLockProcedureIT {

  private static final String CONFERENCE = "audit-anchor-conference";
  private static final String VERIFIER = "destruction-verifier";
  private static final Duration SLACK = Duration.ofMinutes(1);

  @Container private static final PostgreSQLContainer POSTGRES = MigratedPostgres.newContainer();

  private static MigratedPostgres database;
  private static List<String> commands;

  @BeforeAll
  static void migrateAndReadTheGuide() throws IOException {
    database = MigratedPostgres.migrate(POSTGRES);
    Path root =
        Path.of(System.getProperty("basedir", System.getProperty("user.dir")))
            .toAbsolutePath()
            .getParent();
    commands =
        Pattern.compile("```sql\\n(UPDATE public\\.shedlock .*?)\\n```", Pattern.DOTALL)
            .matcher(Files.readString(root.resolve("docs/dev/anchor.md")))
            .results()
            .map(match -> match.group(1))
            .toList();
    assertThat(commands).hasSize(2);
  }

  @BeforeEach
  void clear() throws SQLException {
    try (Connection admin = database.admin();
        Statement statement = admin.createStatement()) {
      statement.execute("DELETE FROM public.shedlock");
    }
  }

  private static String commandOf(String task) {
    return commands.stream()
        .filter(command -> command.contains("'" + task + "'"))
        .findFirst()
        .orElseThrow();
  }

  /** Trava pega há dez minutos, com o prazo a tanto de agora pela hora do banco. */
  private static void lock(String task, String untilFromNow) throws SQLException {
    try (Connection worker = database.connectAs("app_worker");
        PreparedStatement statement =
            worker.prepareStatement(
                "INSERT INTO public.shedlock (name, lock_until, locked_at, locked_by)"
                    + " VALUES (?, now() + ?::interval, now() - interval '10 minutes', 'test')")) {
      statement.setString(1, task);
      statement.setString(2, untilFromNow);
      statement.executeUpdate();
    }
  }

  private static Duration left(String task) throws SQLException {
    try (Connection admin = database.admin();
        PreparedStatement statement =
            admin.prepareStatement(
                "SELECT (EXTRACT(EPOCH FROM lock_until - now()) * 1000)::bigint"
                    + " FROM public.shedlock WHERE name = ?")) {
      statement.setString(1, task);
      try (ResultSet result = statement.executeQuery()) {
        assertThat(result.next()).isTrue();
        return Duration.ofMillis(result.getLong(1));
      }
    }
  }

  private static int runAs(String role, String command) throws SQLException {
    try (Connection connection = database.connectAs(role);
        Statement statement = connection.createStatement()) {
      statement.execute("SET TIME ZONE 'America/Sao_Paulo'");
      return statement.executeUpdate(command);
    }
  }

  @ParameterizedTest
  @CsvSource({CONFERENCE + ",PT2H," + VERIFIER, VERIFIER + ",PT30M," + CONFERENCE})
  void aLockInTheFutureIsCutToTheCeilingOfItsTaskOnly(String task, Duration term, String other)
      throws SQLException {
    lock(task, "30 days");
    lock(other, "30 days");

    assertThat(runAs("app_worker", commandOf(task))).isEqualTo(1);

    assertThat(left(task)).isBetween(term.minus(SLACK), term);
    assertThat(left(other)).isGreaterThan(Duration.ofDays(29));
    assertThat(runAs("app_worker", commandOf(task))).as("de novo").isZero();
  }

  /** A trava de quem ainda roda e a que já venceu ficam como estão. */
  @ParameterizedTest
  @ValueSource(strings = {"20 minutes", "-5 minutes"})
  void aLockWithinItsTermIsLeftAlone(String untilFromNow) throws SQLException {
    for (String task : List.of(CONFERENCE, VERIFIER)) {
      lock(task, untilFromNow);
      Duration before = left(task);

      assertThat(runAs("app_worker", commandOf(task))).as(task).isZero();

      assertThat(left(task)).isBetween(before.minus(SLACK), before);
    }
  }

  @Test
  void theOperationRoleAndTheOtherRolesCannotRunTheCommands() throws SQLException {
    lock(CONFERENCE, "30 days");
    lock(VERIFIER, "30 days");
    try (Connection admin = database.admin();
        Statement statement = admin.createStatement()) {
      admin.setAutoCommit(false);
      for (String role : List.of("app_ops", "app_api", "app_validator")) {
        for (String command : commands) {
          statement.execute("SET LOCAL ROLE " + role);
          assertThatThrownBy(() -> statement.executeUpdate(command))
              .as(role)
              .isInstanceOfSatisfying(
                  SQLException.class, e -> assertThat(e.getSQLState()).isEqualTo("42501"));
          admin.rollback();
        }
      }
    }
  }
}
