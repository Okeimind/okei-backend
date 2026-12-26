package io.github.okeimind.ops.cli;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.db.MigratedPostgres;
import io.github.okeimind.db.StatementDurations;
import io.github.okeimind.db.StatementDurations.Longest;
import io.github.okeimind.ops.cli.OpsToolHarness.Run;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.Locale;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * A maior instrução da ferramenta de operação, medida no servidor com todos os comandos dela, sobre
 * uma base com muitas organizações ({@code okei.ops.load.rows}). O resultado vai para {@code
 * target/ops-timeouts.txt}.
 */
@Testcontainers
class OpsTimeoutMeasureIT {

  private static final Path REPORT = Path.of("target", "ops-timeouts.txt");

  /** O prazo do {@code app_ops}, em milissegundos. */
  private static final double LIMIT = 60_000;

  @Container private static final PostgreSQLContainer POSTGRES = MigratedPostgres.newContainer();

  @Test
  void theLongestStatementOfTheToolFitsTheTimeoutOfItsRole() throws Exception {
    long rows = Long.getLong("okei.ops.load.rows", 5_000L);
    MigratedPostgres database = MigratedPostgres.migrate(POSTGRES);
    try (Connection admin = database.admin();
        Statement statement = admin.createStatement()) {
      statement.execute(
          "INSERT INTO public.organization (id, name, status, created_at)"
              + " SELECT gen_random_uuid(), 'Organização ' || n, 'active', now()"
              + " FROM generate_series(1, "
              + rows
              + ") n");
      StatementDurations.record(admin, "app_ops");
    }
    OpsToolHarness tool = new OpsToolHarness(database);

    String operator =
        id(tool.run("register-operator", "--bootstrap", "--name", "Operador um"), "Operador");
    String second =
        id(
            tool.run("register-operator", "--name", "Operador dois", "--operator", operator),
            "Operador");
    String organization =
        id(
            tool.run(
                "create-organization",
                "--environment",
                "production",
                "--name",
                "Organização nova",
                "--operator",
                operator),
            "Organização");
    assertThat(
            tool.run(
                    "issue-organization-credential",
                    "--organization",
                    organization,
                    "--environment",
                    "production",
                    "--operator",
                    operator)
                .exit())
        .isEqualTo(ExitCode.OK);
    for (String command : new String[] {"deactivate-organization", "reactivate-organization"}) {
      assertThat(tool.run(command, "--organization", organization, "--operator", operator).exit())
          .as(command)
          .isEqualTo(ExitCode.OK);
    }
    assertThat(tool.run("deactivate-operator", "--target", second, "--operator", operator).exit())
        .isEqualTo(ExitCode.OK);

    Longest longest = StatementDurations.longest(POSTGRES).get("app_ops");
    Files.createDirectories(REPORT.getParent());
    Files.writeString(
        REPORT,
        String.format(
            Locale.ROOT,
            "%d organizações; app_ops: %.1f ms em %s%n",
            rows,
            longest.millis(),
            longest.statement()));
    assertThat(longest.millis()).as(longest.statement()).isLessThan(LIMIT);
  }

  private static String id(Run run, String label) {
    assertThat(run.exit()).as(run.err()).isEqualTo(ExitCode.OK);
    return run.id(label).toString();
  }
}
