package io.github.okeimind.tenancy;

import static io.github.okeimind.tenancy.TenantFixtureApplications.PRODUCTION;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.db.MigratedPostgres;
import io.github.okeimind.db.TenantFixtures;
import io.github.okeimind.ops.CapturedLogs;
import io.github.okeimind.ops.Job;
import io.github.okeimind.ops.JobHandler;
import io.github.okeimind.ops.internal.jobs.JobRunner;
import io.github.okeimind.ops.internal.jobs.JobStore;
import io.github.okeimind.shared.UuidV7Generator;
import io.github.okeimind.tenancy.TenantFixtureApplications.BaitRepository;
import io.github.okeimind.tenancy.internal.DeclaredScope;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Jobs executados pela fila no {@link TenantContext}, com o escopo {@code account} do próprio job.
 * O worker roda como {@code app_worker}, pela aplicação Spring com a configuração automática real,
 * com pool de uma conexão: todos os jobs passam pela mesma conexão física e pela mesma thread.
 *
 * <p>O tratador de teste lê a tabela-isca por um repositório de tenant e guarda, por job, as linhas
 * que viu, a conexão e a thread.
 */
@Testcontainers
class TenantJobIT {

  private static final String PROBE = "test.tenant-probe";
  // Tipo próprio do job de tenant inválido: ele fica com o lease e não entra nos lotes dos outros
  // testes.
  private static final String INVALID_PROBE = "test.tenant-invalid";
  private static final Duration LEASE = Duration.ofSeconds(30);

  @Container private static final PostgreSQLContainer POSTGRES = MigratedPostgres.newContainer();

  private static MigratedPostgres database;

  // Dados gerados a cada execução: a organização X com contas irmãs e a organização Y.
  private static final UUID ORG_X = UUID.randomUUID();
  private static final UUID ORG_Y = UUID.randomUUID();
  private static final UUID X1 = UUID.randomUUID();
  private static final UUID X2 = UUID.randomUUID();
  private static final UUID Y1 = UUID.randomUUID();

  private static final Map<UUID, Run> RUNS = new ConcurrentHashMap<>();

  private static ConfigurableApplicationContext worker;
  private static JobRunner runner;
  private static JobStore store;
  private static JdbcTemplate jdbc;
  private static TransactionTemplate plain;

  @BeforeAll
  static void start() throws Exception {
    database = MigratedPostgres.migrate(POSTGRES);
    TenantFixtureApplications.createBaitTable(database);
    try (Connection admin = database.admin()) {
      TenantFixtures.createOrganization(
          admin, ORG_X, "organization", TenantFixtureApplications.CLOCK.instant());
      TenantFixtures.createOrganization(
          admin, ORG_Y, "organization", TenantFixtureApplications.CLOCK.instant());
      for (UUID[] account : new UUID[][] {{ORG_X, X1}, {ORG_X, X2}, {ORG_Y, Y1}}) {
        TenantFixtures.createAccount(
            admin,
            account[1],
            account[0],
            PRODUCTION,
            "account",
            TenantFixtureApplications.CLOCK.instant());
      }
    }
    TenantFixtureApplications.insertBait(database, ORG_X, X1, PRODUCTION, "x1");
    TenantFixtureApplications.insertBait(database, ORG_X, X2, PRODUCTION, "x2");
    TenantFixtureApplications.insertBait(database, ORG_Y, Y1, PRODUCTION, "y1");

    worker =
        TenantFixtureApplications.start(
            WorkerApplication.class,
            POSTGRES,
            database,
            "app_worker",
            1,
            "--okei.jobs.lease=" + LEASE,
            "--okei.jobs.batch-size=10",
            "--okei.jobs.max-attempts=3");
    runner = worker.getBean(JobRunner.class);
    store = worker.getBean(JobStore.class);
    jdbc = worker.getBean(JdbcTemplate.class);
    plain = new TransactionTemplate(worker.getBean(PlatformTransactionManager.class));
  }

  @AfterAll
  static void stop() {
    if (worker != null) {
      worker.close();
    }
  }

  @Test
  void handlerReadsOnlyTheRowsOfItsOwnAccount() throws SQLException {
    UUID siblingSide = insertJob(ORG_X, X1, PRODUCTION, false);
    UUID otherOrganization = insertJob(ORG_Y, Y1, PRODUCTION, false);

    assertThat(runner.runOnce(PROBE)).isEqualTo(2);

    assertThat(RUNS.get(siblingSide).labels()).containsExactly("x1");
    assertThat(RUNS.get(otherOrganization).labels()).containsExactly("y1");
    assertThat(status(siblingSide)).isEqualTo("done");
    assertThat(status(otherOrganization)).isEqualTo("done");
  }

  @Test
  void jobsOfTwoOrganizationsInSequenceOnTheSameConnectionAndThreadInheritNothing()
      throws SQLException {
    UUID first = insertJob(ORG_Y, Y1, PRODUCTION, false);
    UUID second = insertJob(ORG_X, X2, PRODUCTION, false);

    assertThat(runner.runOnce(PROBE)).isEqualTo(2);

    Run firstRun = RUNS.get(first);
    Run secondRun = RUNS.get(second);
    assertThat(firstRun.labels()).containsExactly("y1");
    assertThat(secondRun.labels()).containsExactly("x2");
    assertThat(secondRun.backend()).isEqualTo(firstRun.backend());
    assertThat(secondRun.thread()).isSameAs(firstRun.thread()).isSameAs(Thread.currentThread());
    assertNothingLeftOnTheConnection(firstRun.backend());
  }

  @Test
  void failingHandlerLeavesNoContextForTheNextJob() throws SQLException {
    UUID failing = insertJob(ORG_X, X1, PRODUCTION, true);
    UUID next = insertJob(ORG_Y, Y1, PRODUCTION, false);
    List<String> lines;

    try (CapturedLogs logs = CapturedLogs.start()) {
      assertThat(runner.runOnce(PROBE)).isEqualTo(2);
      lines = logs.lines();
    }

    assertThat(RUNS.get(failing).labels()).containsExactly("x1");
    assertThat(RUNS.get(next).labels()).containsExactly("y1");
    assertThat(RUNS.get(next).backend()).isEqualTo(RUNS.get(failing).backend());
    assertThat(status(failing)).isEqualTo("pending");
    assertThat(status(next)).isEqualTo("done");
    assertNothingLeftOnTheConnection(RUNS.get(next).backend());
    assertNoTenantValueIn(lines);
  }

  /**
   * O banco não aceita ambiente inválido em {@code job}; o teste tira a restrição e a chave de
   * {@code job} neste contêiner para gravar a linha que a aplicação precisa recusar.
   */
  @Test
  void jobWhoseTenantDoesNotCloseNeverReachesTheHandlerAndFollowsTheFailurePath()
      throws SQLException {
    try (Connection admin = database.admin();
        Statement statement = admin.createStatement()) {
      statement.execute(
          "ALTER TABLE public.job DROP CONSTRAINT IF EXISTS job_environment_check,"
              + " DROP CONSTRAINT IF EXISTS job_account_fkey");
    }
    UUID invalid = insertJob(INVALID_PROBE, ORG_X, X1, "staging", false);
    UUID valid = insertJob(INVALID_PROBE, ORG_X, X2, PRODUCTION, false);
    List<String> lines;

    try (CapturedLogs logs = CapturedLogs.start()) {
      assertThat(runner.runOnce(INVALID_PROBE)).isEqualTo(2);
      lines = logs.lines();
    }

    assertThat(RUNS).doesNotContainKey(invalid);
    assertThat(RUNS.get(valid).labels()).containsExactly("x2");
    // Sem contexto não há como gravar a falha: o job fica com o lease e volta à fila quando ele
    // vencer, como qualquer falha que não pôde ser registrada.
    assertThat(status(invalid)).isEqualTo("running");
    assertThat(lines)
        .anyMatch(line ->
            line.contains("could not record the failure") && line.contains(invalid.toString()));
    assertNoTenantValueIn(lines);
    assertThat(DeclaredScope.current()).isEmpty();
  }

  @Test
  void claimRunsWithoutTenantContext() {
    assertThat(DeclaredScope.current()).isEmpty();

    assertThat(store.claim("test.nothing-to-claim", 10, LEASE)).isEmpty();
  }

  // Apoio

  /** O que o tratador viu num job. */
  private record Run(List<String> labels, int backend, Thread thread) {}

  private static void assertNothingLeftOnTheConnection(int backend) {
    assertThat(DeclaredScope.current()).isEmpty();
    plain.executeWithoutResult(status -> {
      assertThat(jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class)).isEqualTo(backend);
      assertThat(
              jdbc.queryForObject(
                  "SELECT coalesce(current_setting('app.scope', true), '')", String.class))
          .isEmpty();
      assertThat(jdbc.queryForList("SELECT label FROM rls_test.tenant_bait", String.class))
          .isEmpty();
    });
  }

  private static void assertNoTenantValueIn(List<String> lines) {
    String text = String.join("\n", lines);
    for (UUID id : List.of(ORG_X, ORG_Y, X1, X2, Y1)) {
      assertThat(text).doesNotContain(id.toString()).doesNotContain(id.toString().replace("-", ""));
    }
    assertThat(text).doesNotContain("open_tenant_context").doesNotContain("set_config");
  }

  /** Grava o job como administrador, com {@code run_at} em ordem de criação. */
  private static UUID insertJob(
      UUID organizationId, UUID accountId, String environment, boolean fail) throws SQLException {
    return insertJob(PROBE, organizationId, accountId, environment, fail);
  }

  private static UUID insertJob(
      String type, UUID organizationId, UUID accountId, String environment, boolean fail)
      throws SQLException {
    UUID id = UUID.randomUUID();
    try (Connection admin = database.admin();
        PreparedStatement statement =
            admin.prepareStatement(
                "INSERT INTO public.job (id, organization_id, account_id, environment, type,"
                    + " payload, max_attempts, run_at, created_at)"
                    + " VALUES (?, ?, ?, ?, ?, ?::jsonb, 3, clock_timestamp() - interval '1 hour',"
                    + " clock_timestamp())")) {
      statement.setObject(1, id);
      statement.setObject(2, organizationId);
      statement.setObject(3, accountId);
      statement.setString(4, environment);
      statement.setString(5, type);
      statement.setString(6, "{\"fail\": " + fail + "}");
      statement.executeUpdate();
    }
    return id;
  }

  private static String status(UUID id) throws SQLException {
    try (Connection admin = database.admin();
        PreparedStatement statement =
            admin.prepareStatement("SELECT status FROM public.job WHERE id = ?")) {
      statement.setObject(1, id);
      try (ResultSet result = statement.executeQuery()) {
        assertThat(result.next()).isTrue();
        return result.getString(1);
      }
    }
  }

  // Sem @Configuration, para a varredura de componentes dos outros testes não a encontrar; o
  // SpringApplicationBuilder registra os métodos @Bean da classe de origem.

  /** Worker com o tratador que lê a isca pelo repositório de tenant. */
  @EnableAutoConfiguration
  static class WorkerApplication {

    @Bean
    Clock clock() {
      return TenantFixtureApplications.clock();
    }

    @Bean
    UuidV7Generator uuidV7Generator() {
      return TenantFixtureApplications.uuidV7Generator();
    }

    @Bean
    BaitRepository baitRepository(DataSource dataSource) {
      return new BaitRepository(dataSource);
    }

    @Bean
    JobHandler probeHandler(BaitRepository bait, JdbcTemplate jdbc) {
      return probe(PROBE, bait, jdbc);
    }

    @Bean
    JobHandler invalidProbeHandler(BaitRepository bait, JdbcTemplate jdbc) {
      return probe(INVALID_PROBE, bait, jdbc);
    }

    private static JobHandler probe(String type, BaitRepository bait, JdbcTemplate jdbc) {
      return new JobHandler() {
        @Override
        public String type() {
          return type;
        }

        @Override
        public void handle(Job job) {
          Integer backend = jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class);
          RUNS.put(
              job.id(),
              new Run(
                  new ArrayList<>(bait.labels()),
                  backend == null ? -1 : backend,
                  Thread.currentThread()));
          if (job.payload().flag("fail")) {
            throw new IllegalStateException("handler failed on purpose");
          }
        }
      };
    }
  }
}
