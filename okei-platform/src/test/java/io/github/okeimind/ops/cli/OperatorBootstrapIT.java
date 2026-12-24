package io.github.okeimind.ops.cli;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.db.MigratedPostgres;
import io.github.okeimind.ops.cli.OpsToolHarness.Run;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.springframework.context.ConfigurableApplicationContext;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Primeiro operador por {@code register-operator --bootstrap}: só com a tabela vazia, sem {@code
 * created_by}, conferido sob a trava consultiva da transação, e duas execuções simultâneas criam um
 * operador só.
 */
@Testcontainers
class OperatorBootstrapIT {

  @Container private static final PostgreSQLContainer POSTGRES = MigratedPostgres.newContainer();

  private static OpsToolHarness tool;

  @BeforeAll
  static void migrate() {
    tool = new OpsToolHarness(MigratedPostgres.migrate(POSTGRES));
  }

  @BeforeEach
  void emptyRegistry() throws SQLException {
    tool.clearOperators();
  }

  @Test
  void bootstrapCreatesTheFirstOperatorWithoutCreatorWithTheClockInstant() throws SQLException {
    Run run = tool.run("register-operator", "--bootstrap", "--name", "Primeira operadora");

    assertThat(run.exit()).isZero();
    assertThat(run.err()).isEmpty();
    UUID id = run.id("Operador");
    assertThat(id.version()).isEqualTo(7);
    assertThat(
            tool.rows(
                "SELECT display_name, status, created_by, status_changed_at, status_changed_by,"
                    + " created_at = ? FROM public.operator",
                java.sql.Timestamp.from(OpsToolHarness.CLOCK.instant())))
        .containsExactly("Primeira operadora|active|null|null|null|true");
  }

  @Test
  void bootstrapIsRefusedWithoutWritingWhenAnyOperatorExistsActiveOrInactive() throws SQLException {
    tool.insertOperator("Operadora inativa", "inactive");

    Run refused = tool.run("register-operator", "--bootstrap", "--name", "Outra");

    assertThat(refused.exit()).isEqualTo(ExitCode.REFUSED);
    assertThat(refused.out()).isEmpty();
    assertThat(refused.err()).isEqualTo("erro: bootstrap_refused\n");
    assertThat(tool.count("SELECT count(*) FROM public.operator")).isEqualTo(1);

    tool.insertOperator("Operadora ativa", "active");
    assertThat(tool.run("register-operator", "--bootstrap", "--name", "Mais uma").exit())
        .isEqualTo(ExitCode.REFUSED);
    assertThat(tool.count("SELECT count(*) FROM public.operator")).isEqualTo(2);
  }

  @Test
  void bootstrapDoesNotTakeAnOperatorArgument() throws SQLException {
    Run refused =
        tool.run(
            "register-operator",
            "--bootstrap",
            "--name",
            "Primeira",
            "--operator",
            UUID.randomUUID().toString());

    assertThat(refused.exit()).isEqualTo(ExitCode.USAGE);
    assertThat(tool.count("SELECT count(*) FROM public.operator")).isZero();
  }

  /**
   * A trava sozinha: com o índice único do operador sem criador derrubado nesta preparação de
   * teste, duas execuções simultâneas ainda criam um operador só. O índice é a segunda barreira, e
   * esta prova mostra que a trava não depende dele. Três rodadas.
   */
  @RepeatedTest(3)
  void theLockAloneKeepsTwoSimultaneousBootstrapsToOneOperator() throws Exception {
    try (Connection admin = tool.database().admin();
        Statement statement = admin.createStatement()) {
      statement.execute("DROP INDEX public.operator_bootstrap_key");
    }
    try {
      twoSimultaneousBootstrapsCreateExactlyOneOperator();
    } finally {
      tool.clearOperators();
      try (Connection admin = tool.database().admin();
          Statement statement = admin.createStatement()) {
        statement.execute(
            "CREATE UNIQUE INDEX operator_bootstrap_key ON public.operator ((true))"
                + " WHERE created_by IS NULL");
      }
    }
  }

  /**
   * Duas execuções liberadas juntas, cada uma com a própria conexão do {@code app_ops}. Um gatilho
   * de teste segura cada {@code INSERT} em {@code operator} por meio segundo antes do {@code
   * COMMIT}: sem a trava, as duas veriam a tabela vazia e gravariam. Três rodadas.
   */
  @RepeatedTest(3)
  void twoSimultaneousBootstrapsCreateExactlyOneOperator() throws Exception {
    try (Connection admin = tool.database().admin();
        Statement statement = admin.createStatement()) {
      statement.execute(
          "CREATE OR REPLACE FUNCTION public.test_slow_operator_insert() RETURNS trigger"
              + " LANGUAGE plpgsql AS $$ BEGIN PERFORM pg_sleep(0.5); RETURN NEW; END $$");
      statement.execute(
          "CREATE TRIGGER test_slow_operator_insert BEFORE INSERT ON public.operator"
              + " FOR EACH ROW EXECUTE FUNCTION public.test_slow_operator_insert()");
    }
    try (ConfigurableApplicationContext context = tool.open()) {
      CountDownLatch release = new CountDownLatch(1);
      ExecutorService pool = Executors.newFixedThreadPool(2);
      try {
        List<Future<Run>> runs = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
          String name = "Simultânea " + i;
          runs.add(
              pool.submit(() -> {
                release.await();
                return OpsToolHarness.run(
                    context, "register-operator", "--bootstrap", "--name", name);
              }));
        }
        release.countDown();
        List<Integer> exits = new ArrayList<>();
        for (Future<Run> run : runs) {
          exits.add(run.get(30, TimeUnit.SECONDS).exit());
        }
        assertThat(exits).containsOnlyOnce(0);
        assertThat(exits).filteredOn(code -> code != 0).hasSize(1);
      } finally {
        pool.shutdownNow();
      }
    } finally {
      try (Connection admin = tool.database().admin();
          Statement statement = admin.createStatement()) {
        statement.execute("DROP TRIGGER test_slow_operator_insert ON public.operator");
        statement.execute("DROP FUNCTION public.test_slow_operator_insert()");
      }
    }
    assertThat(tool.count("SELECT count(*) FROM public.operator")).isEqualTo(1);
    assertThat(tool.count("SELECT count(*) FROM public.operator WHERE created_by IS NULL"))
        .isEqualTo(1);
  }
}
