package io.github.okeimind.ops.cli;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.db.MigratedPostgres;
import io.github.okeimind.ops.cli.OpsToolHarness.Run;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Cadastro de operadores pela ferramenta: quem cadastra fica em {@code created_by}, a inativação
 * grava o instante do relógio e quem inativou, o último operador ativo não é inativado, e os papéis
 * do banco só mexem no cadastro pelas colunas que a matriz permite (ataques por SQL direto com os
 * papéis reais).
 */
@Testcontainers
class OperatorActorIT {

  @Container private static final PostgreSQLContainer POSTGRES = MigratedPostgres.newContainer();

  private static OpsToolHarness tool;

  private UUID first;

  @BeforeAll
  static void migrate() {
    tool = new OpsToolHarness(MigratedPostgres.migrate(POSTGRES));
  }

  @BeforeEach
  void firstOperator() throws SQLException {
    tool.clearOperators();
    OpsToolHarness.CLOCK.set(OpsToolHarness.START);
    first = tool.run("register-operator", "--bootstrap", "--name", "Primeira").id("Operador");
  }

  @Test
  void operatorRegisteredByAnotherRecordsTheCreator() throws SQLException {
    Run run =
        tool.run(
            "register-operator", "--name", "Segunda operadora", "--operator", first.toString());

    assertThat(run.exit()).isZero();
    UUID second = run.id("Operador");
    assertThat(tool.rows("SELECT created_by, status FROM public.operator WHERE id = ?", second))
        .containsExactly(first + "|active");
  }

  @ParameterizedTest
  @ValueSource(
      strings = {"2026-12-14T10:00:00Z", "2026-12-14T10:00:00.500Z", "2026-12-14T10:00:00.123456Z"})
  void deactivationRecordsTheClockInstantAndTheOperatorInTheSameTransaction(String instant)
      throws SQLException {
    UUID second = register("Segunda");
    Instant at = Instant.parse(instant);
    OpsToolHarness.CLOCK.set(at);

    Run run =
        tool.run(
            "deactivate-operator", "--target", second.toString(), "--operator", first.toString());

    assertThat(run.exit()).isZero();
    assertThat(run.outLines()).containsExactly("Operador inativado: " + second);
    assertThat(
            tool.rows(
                "SELECT status, status_changed_by, status_changed_at = ? FROM public.operator"
                    + " WHERE id = ?",
                Timestamp.from(at),
                second))
        .containsExactly("inactive|" + first + "|true");
  }

  @Test
  void theLastActiveOperatorIsNotDeactivated() throws SQLException {
    UUID second = register("Segunda");
    assertThat(
            tool.run(
                    "deactivate-operator",
                    "--target",
                    first.toString(),
                    "--operator",
                    second.toString())
                .exit())
        .isZero();

    Run refused =
        tool.run(
            "deactivate-operator", "--target", second.toString(), "--operator", second.toString());

    assertThat(refused.exit()).isEqualTo(ExitCode.REFUSED);
    assertThat(refused.err()).isEqualTo("erro: last_active_operator\n");
    assertThat(tool.rows("SELECT status FROM public.operator WHERE id = ?", second))
        .containsExactly("active");
  }

  @Test
  void deactivationOfAMissingOrInactiveTargetIsRefused() throws SQLException {
    UUID second = register("Segunda");
    UUID inactive = tool.insertOperator("Inativa", "inactive");

    assertThat(
            tool.run(
                    "deactivate-operator",
                    "--target",
                    UUID.randomUUID().toString(),
                    "--operator",
                    first.toString())
                .err())
        .isEqualTo("erro: target_not_found\n");
    assertThat(
            tool.run(
                    "deactivate-operator",
                    "--target",
                    inactive.toString(),
                    "--operator",
                    second.toString())
                .err())
        .isEqualTo("erro: target_not_active\n");
  }

  // Ataques por SQL direto

  @Test
  void runtimeRoleCannotInsertActivateNorRenameOperators() throws SQLException {
    UUID inactive = tool.insertOperator("Inativa", "inactive");
    try (Connection api = tool.database().connectAs("app_api");
        Statement statement = api.createStatement()) {
      assertDenied(
          statement,
          "INSERT INTO public.operator (id, display_name, created_at) VALUES ('"
              + UUID.randomUUID()
              + "', 'Intrusa', now())");
      assertDenied(
          statement, "UPDATE public.operator SET status = 'active' WHERE id = '" + inactive + "'");
      assertDenied(
          statement,
          "UPDATE public.operator SET display_name = 'Outra' WHERE id = '" + first + "'");
      assertDenied(statement, "SELECT display_name FROM public.operator");
    }
    assertThat(tool.rows("SELECT status FROM public.operator WHERE id = ?", inactive))
        .containsExactly("inactive");
  }

  @Test
  void opsRoleChangesOnlyTheStatusColumnsAndDeletesNothing() throws SQLException {
    try (Connection ops = tool.database().connectAs("app_ops");
        Statement statement = ops.createStatement()) {
      assertDenied(
          statement,
          "UPDATE public.operator SET display_name = 'Outra' WHERE id = '" + first + "'");
      assertDenied(
          statement,
          "UPDATE public.operator SET created_by = '" + first + "' WHERE id = '" + first + "'");
      assertDenied(
          statement, "UPDATE public.operator SET created_at = now() WHERE id = '" + first + "'");
      assertDenied(statement, "DELETE FROM public.operator WHERE id = '" + first + "'");
      assertDenied(statement, "TRUNCATE public.operator");
    }
    assertThat(
            tool.rows("SELECT display_name, created_by FROM public.operator WHERE id = ?", first))
        .containsExactly("Primeira|null");
    // Controle: a inativação pelo comando passa.
    UUID second = register("Segunda");
    assertThat(
            tool.run(
                    "deactivate-operator",
                    "--target",
                    second.toString(),
                    "--operator",
                    first.toString())
                .exit())
        .isZero();
  }

  private UUID register(String name) {
    return tool.run("register-operator", "--name", name, "--operator", first.toString())
        .id("Operador");
  }

  private static void assertDenied(Statement statement, String sql) {
    assertThatThrownBy(() -> statement.execute(sql))
        .as(sql)
        .isInstanceOfSatisfying(
            SQLException.class, error -> assertThat(error.getSQLState()).isEqualTo("42501"));
  }
}
