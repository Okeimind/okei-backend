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
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.context.ConfigurableApplicationContext;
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

  // Restrições da tabela, por SQL direto com o app_ops

  @Test
  void secondOperatorWithoutCreatorIsRefusedByTheIndex() throws SQLException {
    try (Connection ops = tool.database().connectAs("app_ops");
        Statement statement = ops.createStatement()) {
      assertState(
          statement,
          "23505",
          "INSERT INTO public.operator (id, display_name, created_at) VALUES ('"
              + UUID.randomUUID()
              + "', 'Sem criador', now())");
    }
    assertThat(tool.count("SELECT count(*) FROM public.operator WHERE created_by IS NULL"))
        .isEqualTo(1);
  }

  @Test
  void operatorCreatedByItselfIsRefused() throws SQLException {
    UUID id = UUID.randomUUID();
    try (Connection ops = tool.database().connectAs("app_ops");
        Statement statement = ops.createStatement()) {
      assertState(
          statement,
          "23514",
          "INSERT INTO public.operator (id, display_name, created_at, created_by) VALUES ('"
              + id
              + "', 'Autocriada', now(), '"
              + id
              + "')");
    }
    assertThat(tool.count("SELECT count(*) FROM public.operator WHERE id = ?", id)).isZero();
  }

  @Test
  void statusChangeBeforeTheCreationIsRefused() throws SQLException {
    UUID second = register("Segunda");
    try (Connection ops = tool.database().connectAs("app_ops");
        Statement statement = ops.createStatement()) {
      assertState(
          statement,
          "23514",
          "UPDATE public.operator SET status = 'inactive',"
              + " status_changed_at = created_at - interval '1 second', status_changed_by = '"
              + first
              + "' WHERE id = '"
              + second
              + "'");
    }
    assertThat(tool.rows("SELECT status FROM public.operator WHERE id = ?", second))
        .containsExactly("active");
  }

  // Proteções do cadastro em execuções simultâneas

  /**
   * A identidade lê o operador com {@code FOR SHARE}: a inativação dele espera a ação que ele
   * começou e só termina depois dela. A ação segura a transação por 0,6 s num gatilho de teste.
   */
  @Test
  void deactivationOfAnOperatorWaitsForTheActionItIsRunning() throws Exception {
    UUID second = register("Segunda");
    UUID organization =
        tool.run(
                "create-organization",
                "--environment",
                "production",
                "--name",
                "Organização em uso",
                "--operator",
                second.toString())
            .id("Organização");

    List<Finished> runs =
        concurrently(
            "organization",
            "UPDATE",
            new String[] {
              "deactivate-organization",
              "--organization",
              organization.toString(),
              "--operator",
              second.toString()
            },
            new String[] {
              "deactivate-operator", "--target", second.toString(), "--operator", first.toString()
            });

    assertThat(runs.get(0).run().exit()).isZero();
    assertThat(runs.get(1).run().exit()).isZero();
    assertThat(runs.get(1).at())
        .as("the deactivation ends after the action")
        .isGreaterThan(runs.get(0).at());
    Run after =
        tool.run(
            "reactivate-organization",
            "--organization",
            organization.toString(),
            "--operator",
            second.toString());
    assertThat(after.exit()).isEqualTo(ExitCode.OPERATOR_REFUSED);
  }

  /**
   * Os dois últimos operadores ativos inativam a si mesmos ao mesmo tempo. A identidade não as
   * serializa, porque cada uma trava só a própria linha; quem impede que as duas passem é a trava
   * do cadastro, e a segunda termina com {@code registry_busy}. Sobra um operador ativo.
   */
  @Test
  void lastTwoActiveOperatorsDeactivatingThemselvesTogetherLeaveOneActive() throws Exception {
    UUID second = register("Segunda");

    List<Finished> runs =
        concurrently(
            "operator",
            "UPDATE",
            new String[] {
              "deactivate-operator", "--target", first.toString(), "--operator", first.toString()
            },
            new String[] {
              "deactivate-operator", "--target", second.toString(), "--operator", second.toString()
            });

    assertThat(runs.get(0).run().exit()).isZero();
    assertThat(runs.get(1).run().exit()).isEqualTo(ExitCode.REFUSED);
    assertThat(runs.get(1).run().err()).isEqualTo("erro: registry_busy\n");
    assertThat(tool.count("SELECT count(*) FROM public.operator WHERE status = 'active'"))
        .isEqualTo(1);
  }

  // Recuperação quando não sobra operador ativo

  /**
   * Por SQL direto, a credencial do {@code app_ops} inativa todos os operadores: a ferramenta
   * recusa todo comando que exige {@code --operator}, e o {@code --bootstrap} não serve, porque a
   * tabela não está vazia. Reativar um operador pelo mesmo SQL devolve a ferramenta ao normal.
   */
  @Test
  void everyOperatorDeactivatedBySqlStopsTheToolAndReactivatingOneBringsItBack() throws Exception {
    UUID second = register("Segunda");
    UUID organization =
        tool.run(
                "create-organization",
                "--environment",
                "production",
                "--name",
                "Antes da parada",
                "--operator",
                first.toString())
            .id("Organização");
    try (Connection ops = tool.database().connectAs("app_ops");
        Statement statement = ops.createStatement()) {
      assertThat(
              statement.executeUpdate(
                  "UPDATE public.operator SET status = 'inactive', status_changed_at = now(),"
                      + " status_changed_by = id WHERE status = 'active'"))
          .isEqualTo(2);
    }
    String org = organization.toString();
    for (UUID operator : List.of(first, second)) {
      String id = operator.toString();
      for (String[] command :
          List.of(
              new String[] {"register-operator", "--name", "Nova", "--operator", id},
              new String[] {"deactivate-operator", "--target", id, "--operator", id},
              new String[] {
                "create-organization", "--environment", "sandbox", "--name", "Org", "--operator", id
              },
              new String[] {
                "issue-organization-credential",
                "--organization",
                org,
                "--environment",
                "production",
                "--operator",
                id
              },
              new String[] {"deactivate-organization", "--organization", org, "--operator", id},
              new String[] {"reactivate-organization", "--organization", org, "--operator", id})) {
        assertThat(tool.run(command).exit()).as(command[0]).isEqualTo(ExitCode.OPERATOR_REFUSED);
      }
    }
    assertThat(tool.run("register-operator", "--bootstrap", "--name", "Outra").err())
        .isEqualTo("erro: bootstrap_refused\n");

    try (Connection ops = tool.database().connectAs("app_ops");
        Statement statement = ops.createStatement()) {
      assertThat(
              statement.executeUpdate(
                  "UPDATE public.operator SET status = 'active', status_changed_at = now(),"
                      + " status_changed_by = id WHERE id = '"
                      + first
                      + "'"))
          .isEqualTo(1);
    }
    assertThat(
            tool.run(
                    "deactivate-organization",
                    "--organization",
                    org,
                    "--operator",
                    first.toString())
                .exit())
        .isZero();
  }

  /** Execução terminada e o instante relativo em que terminou. */
  private record Finished(Run run, long at) {}

  /**
   * A primeira execução começa; a segunda, 150 ms depois, em outro processo da ferramenta, com um
   * gatilho de teste que segura cada linha alterada da tabela por 0,6 s.
   */
  private static List<Finished> concurrently(
      String table, String event, String[] firstArgs, String[] secondArgs) throws Exception {
    try (Connection admin = tool.database().admin();
        Statement statement = admin.createStatement()) {
      statement.execute(
          "CREATE FUNCTION public.test_actor_delay() RETURNS trigger LANGUAGE plpgsql AS"
              + " $$ BEGIN PERFORM pg_sleep(0.6); RETURN NEW; END $$");
      statement.execute(
          "CREATE TRIGGER test_actor_delay BEFORE "
              + event
              + " ON public."
              + table
              + " FOR EACH ROW EXECUTE FUNCTION public.test_actor_delay()");
    }
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try (ConfigurableApplicationContext one = tool.open();
        ConfigurableApplicationContext two = tool.open()) {
      long start = System.nanoTime();
      Future<Finished> a =
          pool.submit(
              () -> new Finished(OpsToolHarness.run(one, firstArgs), System.nanoTime() - start));
      Thread.sleep(150);
      Future<Finished> b =
          pool.submit(
              () -> new Finished(OpsToolHarness.run(two, secondArgs), System.nanoTime() - start));
      return List.of(a.get(30, TimeUnit.SECONDS), b.get(30, TimeUnit.SECONDS));
    } finally {
      pool.shutdownNow();
      try (Connection admin = tool.database().admin();
          Statement statement = admin.createStatement()) {
        statement.execute("DROP TRIGGER test_actor_delay ON public." + table);
        statement.execute("DROP FUNCTION public.test_actor_delay()");
      }
    }
  }

  private static void assertState(Statement statement, String state, String sql) {
    assertThatThrownBy(() -> statement.execute(sql))
        .as(sql)
        .isInstanceOfSatisfying(
            SQLException.class, error -> assertThat(error.getSQLState()).isEqualTo(state));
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
