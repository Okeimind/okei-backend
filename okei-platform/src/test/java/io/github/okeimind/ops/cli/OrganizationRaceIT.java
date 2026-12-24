package io.github.okeimind.ops.cli;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.db.MigratedPostgres;
import io.github.okeimind.ops.cli.OpsToolHarness.Run;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.context.ConfigurableApplicationContext;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Corridas entre comandos que leem o estado da organização: duas mudanças de estado da mesma
 * organização e a emissão de credencial ao lado da desativação, nas duas ordens. A leitura do
 * estado trava a linha, então a segunda execução espera a primeira e relê o estado confirmado. Um
 * gatilho de teste segura a primeira transação por 0,6 s depois de ela ler o estado, para a segunda
 * chegar enquanto a primeira está aberta. Três rodadas.
 */
@Testcontainers
class OrganizationRaceIT {

  @Container private static final PostgreSQLContainer POSTGRES = MigratedPostgres.newContainer();

  private static OpsToolHarness tool;
  private static String operator;
  private static ConfigurableApplicationContext first;
  private static ConfigurableApplicationContext second;

  @BeforeAll
  static void start() {
    tool =
        new OpsToolHarness(
            MigratedPostgres.migrate(POSTGRES),
            Map.of("spring.datasource.hikari.maximum-pool-size", 4));
    operator = tool.run("register-operator", "--bootstrap", "--name", "Corridas").value("Operador");
    first = tool.open();
    second = tool.open();
  }

  @AfterAll
  static void stop() {
    first.close();
    second.close();
  }

  private static UUID organization() {
    return tool.run(
            "create-organization",
            "--environment",
            "production",
            "--name",
            "Corrida " + UUID.randomUUID(),
            "--operator",
            operator)
        .id("Organização");
  }

  @RepeatedTest(3)
  void twoDeactivationsOfTheSameOrganizationRecordOneEventPerEnvironment() throws Exception {
    UUID target = organization();
    String[] deactivate = statusCommand("deactivate-organization", target);

    List<Run> runs = slowly("organization", "UPDATE", deactivate, deactivate);

    assertThat(runs.get(0).exit()).isZero();
    assertThat(runs.get(1).exit()).isEqualTo(ExitCode.REFUSED);
    assertThat(runs.get(1).err()).isEqualTo("erro: organization_not_active\n");
    assertThat(events(target, "organization.deactivated"))
        .containsExactly("production|3", "sandbox|1");
  }

  @RepeatedTest(3)
  void twoReactivationsOfTheSameOrganizationRecordOneEventPerEnvironment() throws Exception {
    UUID target = organization();
    assertThat(tool.run(statusCommand("deactivate-organization", target)).exit()).isZero();
    String[] reactivate = statusCommand("reactivate-organization", target);

    List<Run> runs = slowly("organization", "UPDATE", reactivate, reactivate);

    assertThat(runs.get(0).exit()).isZero();
    assertThat(runs.get(1).exit()).isEqualTo(ExitCode.REFUSED);
    assertThat(runs.get(1).err()).isEqualTo("erro: organization_not_deactivated\n");
    assertThat(events(target, "organization.reactivated"))
        .containsExactly("production|4", "sandbox|2");
  }

  /**
   * A emissão começa primeiro e segura a linha; a desativação espera e entra depois. Na trilha do
   * ambiente, a credencial vem antes da desativação.
   */
  @RepeatedTest(3)
  void credentialIssuedBeforeTheDeactivationComesFirstInTheTrail() throws Exception {
    UUID target = organization();

    List<Run> runs =
        slowly(
            "api_credential",
            "INSERT",
            issueCommand(target),
            statusCommand("deactivate-organization", target));

    assertThat(runs.get(0).exit()).isZero();
    assertThat(runs.get(1).exit()).isZero();
    assertThat(
            tool.rows(
                "SELECT seq, event_type FROM public.audit_event WHERE scope_id = ?"
                    + " AND environment = 'sandbox' ORDER BY seq",
                target))
        .containsExactly("1|credential.created", "2|organization.deactivated");
  }

  /**
   * A desativação começa primeiro e segura a linha; a emissão espera, relê o estado confirmado e é
   * recusada sem criar nada.
   */
  @RepeatedTest(3)
  void credentialWaitingForAStartedDeactivationIsRefused() throws Exception {
    UUID target = organization();
    long credentials =
        tool.count("SELECT count(*) FROM public.api_credential WHERE organization_id = ?", target);

    List<Run> runs =
        slowly(
            "organization",
            "UPDATE",
            statusCommand("deactivate-organization", target),
            issueCommand(target));

    assertThat(runs.get(0).exit()).isZero();
    assertThat(runs.get(1).exit()).isEqualTo(ExitCode.REFUSED);
    assertThat(runs.get(1).err()).isEqualTo("erro: organization_not_active\n");
    assertThat(runs.get(1).out()).isEmpty();
    assertThat(
            tool.count(
                "SELECT count(*) FROM public.api_credential WHERE organization_id = ?", target))
        .isEqualTo(credentials);
    assertThat(
            tool.rows(
                "SELECT seq, event_type FROM public.audit_event WHERE scope_id = ?"
                    + " AND environment = 'sandbox' ORDER BY seq",
                target))
        .containsExactly("1|organization.deactivated");
  }

  /**
   * Quem grava evento na cadeia da organização por fora da ferramenta (uma conexão {@code app_api}
   * na ordem do escritor da trilha: trava a cabeça, insere o evento, avança a cabeça) segura a
   * cabeça enquanto a ferramenta trava a organização e espera a cabeça. O evento da API pede {@code
   * FOR KEY SHARE} na organização pela chave estrangeira, que a trava da ferramenta não bloqueia: a
   * API grava, a ferramenta segue depois dela, e o banco não conta deadlock. Desativar e emitir.
   */
  @ParameterizedTest
  @ValueSource(strings = {"deactivate-organization", "issue-organization-credential"})
  void eventWrittenOnTheOrganizationChainOutsideTheToolDoesNotDeadlockWithIt(String command)
      throws Exception {
    UUID target = organization();
    String[] args =
        command.equals("deactivate-organization")
            ? statusCommand(command, target)
            : new String[] {
              command,
              "--organization",
              target.toString(),
              "--environment",
              "production",
              "--operator",
              operator
            };
    long deadlocks = deadlocks();
    ExecutorService pool = Executors.newSingleThreadExecutor();
    Run run;
    try (Connection api = tool.database().connectAs("app_api")) {
      api.setAutoCommit(false);
      try (Statement statement = api.createStatement()) {
        statement.execute(
            "SELECT public.open_tenant_context('org', 'production', '" + target + "', NULL)");
        statement.execute(
            "SELECT last_seq FROM public.audit_chain WHERE environment = 'production'"
                + " AND scope_type = 'organization' AND scope_id = '"
                + target
                + "' FOR UPDATE");
        Future<Run> running = pool.submit(() -> OpsToolHarness.run(first, args));
        Thread.sleep(700);
        statement.execute(
            "INSERT INTO public.audit_event (environment, scope_type, scope_id, seq,"
                + " organization_id, event_type, occurred_at, actor_type, actor_id, prev_hash, hash,"
                + " payload) SELECT 'production', 'organization', '"
                + target
                + "', c.last_seq + 1, '"
                + target
                + "', 'organization.created', now(), 'credential', '"
                + UUID.randomUUID()
                + "', c.last_hash, repeat('a', 64), '{}' FROM public.audit_chain c"
                + " WHERE c.scope_type = 'organization'");
        statement.execute(
            "UPDATE public.audit_chain SET last_seq = last_seq + 1, last_hash = repeat('a', 64)"
                + " WHERE scope_type = 'organization'");
        api.commit();
        run = running.get(60, TimeUnit.SECONDS);
      }
    } finally {
      pool.shutdownNow();
    }

    assertThat(run.exit()).as(run.err()).isZero();
    assertThat(deadlocks()).isEqualTo(deadlocks);
    assertThat(
            tool.rows(
                "SELECT seq, actor_type FROM public.audit_event WHERE scope_id = ?"
                    + " AND environment = 'production' AND seq > 2 ORDER BY seq",
                target))
        .containsExactly("3|credential", "4|operator");
  }

  private static long deadlocks() throws SQLException {
    return tool.count("SELECT deadlocks FROM pg_stat_database WHERE datname = current_database()");
  }

  private static String[] statusCommand(String command, UUID target) {
    return new String[] {command, "--organization", target.toString(), "--operator", operator};
  }

  private static String[] issueCommand(UUID target) {
    return new String[] {
      "issue-organization-credential",
      "--organization",
      target.toString(),
      "--environment",
      "sandbox",
      "--operator",
      operator
    };
  }

  private static List<String> events(UUID target, String type) throws SQLException {
    return tool.rows(
        "SELECT environment, seq FROM public.audit_event WHERE scope_id = ? AND event_type = ?"
            + " ORDER BY environment, seq",
        target,
        type);
  }

  /**
   * Roda as duas execuções em processos diferentes da ferramenta: a primeira começa, e a segunda
   * começa 150 ms depois, com o gatilho de teste segurando a primeira por 0,6 s.
   */
  private static List<Run> slowly(
      String table, String event, String[] firstArgs, String[] secondArgs) throws Exception {
    admin(
        "CREATE FUNCTION public.test_race_delay() RETURNS trigger LANGUAGE plpgsql AS"
            + " $$ BEGIN PERFORM pg_sleep(0.6); RETURN NEW; END $$",
        "CREATE TRIGGER test_race_delay BEFORE "
            + event
            + " ON public."
            + table
            + " FOR EACH ROW EXECUTE FUNCTION public.test_race_delay()");
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      Future<Run> one = pool.submit(() -> OpsToolHarness.run(first, firstArgs));
      Thread.sleep(150);
      Future<Run> two = pool.submit(() -> OpsToolHarness.run(second, secondArgs));
      return List.of(one.get(30, TimeUnit.SECONDS), two.get(30, TimeUnit.SECONDS));
    } finally {
      pool.shutdownNow();
      admin(
          "DROP TRIGGER test_race_delay ON public." + table,
          "DROP FUNCTION public.test_race_delay()");
    }
  }

  private static void admin(String... statements) throws SQLException {
    try (Connection admin = tool.database().admin();
        Statement statement = admin.createStatement()) {
      for (String sql : statements) {
        statement.execute(sql);
      }
    }
  }
}
