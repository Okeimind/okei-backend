package io.github.okeimind.db;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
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
 * A {@code control_run}, com a última conclusão da conferência diária da âncora e do verificador de
 * destruição: colunas, restrições, dono e grants por literal, e as iscas pelo papel real, pelo dono
 * e pelo administrador. O instante é sempre do relógio do banco.
 */
@Testcontainers
class ControlRunSchemaIT {

  /** O comando que o {@code worker} usa, sem informar o instante. */
  private static final String RECORD =
      "INSERT INTO public.control_run (control, environment) VALUES ('%s', '%s')"
          + " ON CONFLICT (control, environment)"
          + " DO UPDATE SET conclusions = control_run.conclusions + 1";

  private static final String OUTSIDE_INSTANT = "CR001";
  private static final String NOT_ONE_CONCLUSION = "CR002";
  private static final String NO_REMOVAL = "CR003";

  @Container private static final PostgreSQLContainer POSTGRES = MigratedPostgres.newContainer();

  private static MigratedPostgres database;
  private static ControlRunFixture runs;

  @BeforeAll
  static void migrate() {
    database = MigratedPostgres.migrate(POSTGRES);
    runs = new ControlRunFixture(database);
  }

  @BeforeEach
  void clear() throws SQLException {
    runs.clear();
  }

  private static List<String> strings(String sql) throws SQLException {
    try (Connection admin = database.admin();
        Statement statement = admin.createStatement();
        ResultSet result = statement.executeQuery(sql)) {
      List<String> rows = new ArrayList<>();
      while (result.next()) {
        rows.add(result.getString(1));
      }
      return rows;
    }
  }

  private static String sqlState(Connection connection, String sql) throws SQLException {
    try (Statement statement = connection.createStatement()) {
      statement.execute(sql);
      return "none";
    } catch (SQLException e) {
      return e.getSQLState();
    }
  }

  /** SQLSTATE do comando pelo {@code app_worker}, confirmado quando passa. */
  private static String asWorker(String sql) throws SQLException {
    try (Connection worker = database.connectAs("app_worker")) {
      return sqlState(worker, sql);
    }
  }

  /** SQLSTATE do comando pelo dono da tabela e pelo administrador, que têm de ser iguais. */
  private static String asOwnerAndAdministrator(String sql) throws SQLException {
    String owner;
    try (Connection admin = database.admin()) {
      admin.setAutoCommit(false);
      try (Statement statement = admin.createStatement()) {
        statement.execute("SET LOCAL ROLE app_migrator");
      }
      owner = sqlState(admin, sql);
      admin.rollback();
      assertThat(sqlState(admin, sql)).as("administrador").isEqualTo(owner);
      admin.rollback();
    }
    return owner;
  }

  private static String record(String control, String environment) {
    return RECORD.formatted(control, environment);
  }

  @Test
  void columnsConstraintsOwnerAndTriggersAreTheExpectedOnes() throws SQLException {
    assertThat(
            strings(
                "SELECT a.attname || ' ' || format_type(a.atttypid, a.atttypmod)"
                    + " || CASE WHEN a.attnotnull THEN ' not null' ELSE '' END"
                    + " || coalesce(' default ' || pg_get_expr(d.adbin, d.adrelid), '')"
                    + " FROM pg_attribute a"
                    + " LEFT JOIN pg_attrdef d ON d.adrelid = a.attrelid AND d.adnum = a.attnum"
                    + " WHERE a.attrelid = 'public.control_run'::regclass AND a.attnum > 0"
                    + " AND NOT a.attisdropped ORDER BY a.attnum"))
        .containsExactly(
            "control text not null",
            "environment text not null",
            "concluded_at timestamp with time zone not null",
            "conclusions bigint not null default 1");
    assertThat(
            strings(
                "SELECT conname FROM pg_constraint"
                    + " WHERE conrelid = 'public.control_run'::regclass AND contype <> 'n'"
                    + " ORDER BY conname"))
        .containsExactly(
            "control_run_control_check",
            "control_run_environment_check",
            "control_run_pkey",
            "control_run_scope_check");
    assertThat(
            strings(
                "SELECT pg_get_userbyid(relowner) || ' ' || relrowsecurity || ' ' || relkind::text"
                    + " FROM pg_class WHERE oid = 'public.control_run'::regclass"))
        .containsExactly("app_migrator false r");
    assertThat(
            strings(
                "SELECT t.tgname || ' ' || t.tgtype || ' ' || t.tgenabled::text || ' '"
                    + " || pg_get_userbyid(p.proowner) || ' ' || p.prosecdef || ' '"
                    + " || array_to_string(p.proconfig, '|')"
                    + " FROM pg_trigger t JOIN pg_proc p ON p.oid = t.tgfoid"
                    + " WHERE t.tgrelid = 'public.control_run'::regclass AND NOT t.tgisinternal"
                    + " ORDER BY 1"))
        .containsExactly(
            "control_run_database_time 23 O app_migrator false search_path=pg_catalog, pg_temp",
            "control_run_no_removal 42 O app_migrator false search_path=pg_catalog, pg_temp");
  }

  /** Matriz fixa: só o {@code app_worker}, e nas colunas que o comando da conclusão usa. */
  @Test
  void onlyTheWorkerHasGrantsAndNeverOnTheInstant() throws SQLException {
    assertThat(
            strings(
                "SELECT coalesce(r.rolname, 'public') || ' ' || g.privilege_type"
                    + " FROM pg_class c CROSS JOIN LATERAL aclexplode(c.relacl) g"
                    + " LEFT JOIN pg_roles r ON r.oid = g.grantee"
                    + " WHERE c.oid = 'public.control_run'::regclass AND g.grantee <> c.relowner"))
        .containsExactly("app_worker SELECT");
    assertThat(
            strings(
                "SELECT coalesce(r.rolname, 'public') || ' ' || a.attname || ' '"
                    + " || g.privilege_type FROM pg_attribute a"
                    + " CROSS JOIN LATERAL aclexplode(a.attacl) g"
                    + " LEFT JOIN pg_roles r ON r.oid = g.grantee"
                    + " WHERE a.attrelid = 'public.control_run'::regclass ORDER BY 1"))
        .containsExactly(
            "app_worker conclusions UPDATE",
            "app_worker control INSERT",
            "app_worker environment INSERT");
  }

  /** Cada conclusão grava a hora do banco e soma um; a do outro ambiente não muda. */
  @Test
  void theWorkerRecordsAConclusionWithTheDatabaseTime() throws SQLException {
    assertThat(asWorker(record("anchor_conference", "production"))).isEqualTo("none");
    runs.concludedAgo("anchor_conference", "sandbox", "5 hours");
    ControlRunFixture.Row first = runs.row("anchor_conference", "production").orElseThrow();
    assertThat(first.secondsAgo()).isBetween(0.0, 60.0);
    assertThat(first.conclusions()).isEqualTo(1);

    assertThat(asWorker(record("anchor_conference", "production"))).isEqualTo("none");
    ControlRunFixture.Row second = runs.row("anchor_conference", "production").orElseThrow();
    assertThat(second.concludedAt()).isAfter(first.concludedAt());
    assertThat(second.conclusions()).isEqualTo(2);
    assertThat(runs.row("anchor_conference", "sandbox").orElseThrow().secondsAgo())
        .isGreaterThan(17_999);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "UPDATE public.control_run SET concluded_at = now()",
        "UPDATE public.control_run SET environment = 'sandbox'",
        "INSERT INTO public.control_run (control, environment, concluded_at)"
            + " VALUES ('destruction_verifier', 'all', now())",
        "INSERT INTO public.control_run (control, environment, conclusions)"
            + " VALUES ('destruction_verifier', 'all', 1)",
        "DELETE FROM public.control_run",
        "TRUNCATE public.control_run"
      })
  void theWorkerHasNoPrivilegeForAnythingElse(String sql) throws SQLException {
    assertThat(asWorker(record("anchor_conference", "production"))).isEqualTo("none");

    assertThat(asWorker(sql)).isEqualTo("42501");
  }

  @ParameterizedTest
  @ValueSource(strings = {"app_api", "app_seal", "app_validator", "app_ops", "app_queue"})
  void noOtherRoleReadsTheTable(String role) throws SQLException {
    try (Connection admin = database.admin();
        Statement statement = admin.createStatement()) {
      admin.setAutoCommit(false);
      statement.execute("SET LOCAL ROLE " + role);
      assertThat(sqlState(admin, "SELECT * FROM public.control_run")).isEqualTo("42501");
      admin.rollback();
    }
  }

  /** O instante de fora é recusado também do dono e do administrador, no futuro ou não. */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "UPDATE public.control_run SET concluded_at = now() + interval '30 days'",
        "UPDATE public.control_run SET concluded_at = concluded_at - interval '1 day',"
            + " conclusions = conclusions + 1",
        "INSERT INTO public.control_run (control, environment, concluded_at)"
            + " VALUES ('destruction_verifier', 'all', now())"
      })
  void anInstantFromOutsideIsRefusedAlsoFromTheOwner(String sql) throws SQLException {
    runs.concludedAgo("anchor_conference", "production", "1 hour");

    assertThat(asOwnerAndAdministrator(sql)).isEqualTo(OUTSIDE_INSTANT);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "UPDATE public.control_run SET conclusions = conclusions - 1",
        "UPDATE public.control_run SET conclusions = conclusions",
        "UPDATE public.control_run SET conclusions = conclusions + 2",
        "UPDATE public.control_run SET conclusions = conclusions + 1, environment = 'sandbox'",
        "INSERT INTO public.control_run (control, environment, conclusions)"
            + " VALUES ('destruction_verifier', 'all', 7)"
      })
  void theCountOnlyMovesOneForward(String sql) throws SQLException {
    runs.concludedAgo("anchor_conference", "production", "1 hour");

    assertThat(asOwnerAndAdministrator(sql)).isEqualTo(NOT_ONE_CONCLUSION);
  }

  @Test
  void theWorkerCannotMoveTheCountBack() throws SQLException {
    assertThat(asWorker(record("anchor_conference", "production"))).isEqualTo("none");

    assertThat(asWorker("UPDATE public.control_run SET conclusions = conclusions - 1"))
        .isEqualTo(NOT_ONE_CONCLUSION);
  }

  /** O relógio do banco estava adiantado e foi corrigido: a conclusão seguinte corrige a linha. */
  @Test
  void theNextConclusionCorrectsAnInstantLeftInTheFuture() throws SQLException {
    runs.concludedAgo("destruction_verifier", "all", "-30 days");
    assertThat(runs.row("destruction_verifier", "all").orElseThrow().secondsAgo()).isNegative();

    assertThat(asWorker(record("destruction_verifier", "all"))).isEqualTo("none");

    ControlRunFixture.Row corrected = runs.row("destruction_verifier", "all").orElseThrow();
    assertThat(corrected.secondsAgo()).isBetween(0.0, 60.0);
    assertThat(corrected.conclusions()).isEqualTo(2);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "DELETE FROM public.control_run",
        "DELETE FROM public.control_run WHERE false",
        "TRUNCATE public.control_run"
      })
  void nobodyRemovesARow(String sql) throws SQLException {
    runs.concludedAgo("anchor_conference", "production", "1 hour");

    assertThat(asOwnerAndAdministrator(sql)).isEqualTo(NO_REMOVAL);
  }

  @ParameterizedTest
  @CsvSource({
    "keystore_rewrite,all",
    "anchor_conference,staging",
    "anchor_conference,all",
    "destruction_verifier,production",
    "destruction_verifier,sandbox"
  })
  void controlsAndEnvironmentsOutsideTheListAreRefused(String control, String environment)
      throws SQLException {
    assertThat(asWorker(record(control, environment))).isEqualTo("23514");
    assertThat(asOwnerAndAdministrator(record(control, environment))).isEqualTo("23514");
  }
}
