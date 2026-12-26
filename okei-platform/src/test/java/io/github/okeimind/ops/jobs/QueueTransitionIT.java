package io.github.okeimind.ops.jobs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.db.MigratedPostgres;
import io.github.okeimind.db.TenantFixtures;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.postgresql.util.PSQLException;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Estado da fila só por função, com o token de lease: grants de coluna de {@code job}, o ataque de
 * um worker com SQL arbitrário no contexto da conta do job, as funções de transição com token
 * errado, nulo ou de reivindicação anterior, e com contexto ausente, de outra conta, de outra
 * organização, de outro ambiente ou de escopo {@code org}.
 *
 * <p>Os jobs são gravados pelo administrador do banco. O tempo da fila é o relógio do banco: para o
 * lease vencer sem espera, o administrador grava {@code lease_until} no passado ({@link
 * #expireLease}). Nenhuma asserção depende de latência.
 */
@Testcontainers
class QueueTransitionIT {

  private static final UUID ORGANIZATION = UUID.randomUUID();
  private static final UUID ACCOUNT = UUID.randomUUID();
  private static final UUID SIBLING_ACCOUNT = UUID.randomUUID();
  private static final UUID OTHER_ORGANIZATION = UUID.randomUUID();
  private static final UUID OTHER_ACCOUNT = UUID.randomUUID();
  private static final String ENVIRONMENT = "production";

  private static final Context OWN = new Context("account", ENVIRONMENT, ORGANIZATION, ACCOUNT);

  /** Colunas de job, fixas no teste. Coluna nova pede revisão da matriz abaixo. */
  private static final List<String> JOB_COLUMNS =
      List.of(
          "id",
          "organization_id",
          "account_id",
          "environment",
          "type",
          "payload",
          "status",
          "attempts",
          "max_attempts",
          "run_at",
          "lease_until",
          "last_error",
          "created_at",
          "finished_at",
          "lease_token");

  private static final List<String> READABLE_BY_WORKERS =
      JOB_COLUMNS.stream().filter(column -> !column.equals("lease_token")).toList();

  private static final List<String> MATRIX_ROLES =
      List.of("app_api", "app_worker", "app_seal", "app_validator", "app_queue", "app_bootstrap");

  private static final List<String> COLUMN_PRIVILEGES =
      List.of("SELECT", "INSERT", "UPDATE", "REFERENCES");

  private static final List<String> TABLE_PRIVILEGES = List.of("DELETE", "TRUNCATE", "TRIGGER");

  private static final Duration LEASE = Duration.ofMinutes(5);

  @Container private static final PostgreSQLContainer POSTGRES = MigratedPostgres.newContainer();

  private static MigratedPostgres database;
  private static final AtomicInteger SEQUENCE = new AtomicInteger();

  @BeforeAll
  static void start() throws SQLException {
    database = MigratedPostgres.migrate(POSTGRES);
    Instant now = Instant.parse("2026-03-02T12:00:00Z");
    try (Connection admin = database.admin()) {
      TenantFixtures.createOrganization(admin, ORGANIZATION, "organization", now);
      TenantFixtures.createOrganization(admin, OTHER_ORGANIZATION, "other", now);
      TenantFixtures.createAccount(admin, ACCOUNT, ORGANIZATION, ENVIRONMENT, "account", now);
      TenantFixtures.createAccount(
          admin, SIBLING_ACCOUNT, ORGANIZATION, ENVIRONMENT, "sibling", now);
      TenantFixtures.createAccount(
          admin, OTHER_ACCOUNT, OTHER_ORGANIZATION, ENVIRONMENT, "other", now);
    }
  }

  // Grants de coluna

  /** Matriz esperada: papel, coluna e privilégio, fixa no teste. */
  private static List<String> expectedMatrix() {
    List<String> expected = new ArrayList<>();
    for (String column :
        List.of(
            "id",
            "organization_id",
            "account_id",
            "environment",
            "type",
            "payload",
            "max_attempts",
            "run_at",
            "created_at")) {
      expected.add("app_api " + column + " INSERT");
    }
    for (String role : List.of("app_worker", "app_seal")) {
      for (String column : READABLE_BY_WORKERS) {
        expected.add(role + " " + column + " SELECT");
      }
    }
    for (String column : List.of("id", "status", "attempts", "lease_token")) {
      expected.add("app_queue " + column + " SELECT");
    }
    for (String column :
        List.of(
            "status",
            "attempts",
            "run_at",
            "lease_until",
            "lease_token",
            "last_error",
            "finished_at")) {
      expected.add("app_queue " + column + " UPDATE");
    }
    for (String column : JOB_COLUMNS) {
      expected.add("app_bootstrap " + column + " SELECT");
    }
    for (String column : List.of("status", "attempts", "lease_until", "lease_token")) {
      expected.add("app_bootstrap " + column + " UPDATE");
    }
    expected.sort(null);
    return expected;
  }

  private static List<String> jobPrivileges(Connection connection) throws SQLException {
    try (PreparedStatement statement =
        connection.prepareStatement(
            """
            SELECT role_name || ' ' || a.attname || ' ' || privilege
              FROM unnest(?::text[]) AS role_name,
                   pg_catalog.pg_attribute a,
                   unnest(?::text[]) AS privilege
             WHERE a.attrelid = 'public.job'::regclass AND a.attnum > 0 AND NOT a.attisdropped
               AND pg_catalog.has_column_privilege(role_name, a.attrelid, a.attnum, privilege)
            UNION ALL
            SELECT role_name || ' table ' || privilege
              FROM unnest(?::text[]) AS role_name, unnest(?::text[]) AS privilege
             WHERE pg_catalog.has_table_privilege(role_name, 'public.job', privilege)
             ORDER BY 1
            """)) {
      statement.setArray(1, connection.createArrayOf("text", MATRIX_ROLES.toArray()));
      statement.setArray(2, connection.createArrayOf("text", COLUMN_PRIVILEGES.toArray()));
      statement.setArray(3, connection.createArrayOf("text", MATRIX_ROLES.toArray()));
      statement.setArray(4, connection.createArrayOf("text", TABLE_PRIVILEGES.toArray()));
      List<String> rows = new ArrayList<>();
      try (ResultSet result = statement.executeQuery()) {
        while (result.next()) {
          rows.add(result.getString(1));
        }
      }
      rows.sort(null);
      return rows;
    }
  }

  @Test
  void jobColumnGrantsAreTheFixedMatrix() throws SQLException {
    try (Connection admin = database.admin()) {
      assertThat(
              strings(
                  admin,
                  "SELECT attname FROM pg_catalog.pg_attribute WHERE attrelid ="
                      + " 'public.job'::regclass AND attnum > 0 AND NOT attisdropped"
                      + " ORDER BY attnum"))
          .containsExactlyElementsOf(JOB_COLUMNS);
      assertThat(jobPrivileges(admin)).containsExactlyElementsOf(expectedMatrix());
    }
  }

  @Test
  void grantMatrixCheckPointsToAnUpdateGivenBackToTheWorker() throws SQLException {
    try (Connection admin = database.admin()) {
      admin.setAutoCommit(false);
      try (Statement statement = admin.createStatement()) {
        statement.execute("GRANT UPDATE (lease_until) ON public.job TO app_worker");
        statement.execute("GRANT SELECT ON public.job TO app_seal");

        List<String> expected = new ArrayList<>(expectedMatrix());
        expected.add("app_worker lease_until UPDATE");
        expected.add("app_seal lease_token SELECT");
        expected.sort(null);
        assertThat(jobPrivileges(admin)).containsExactlyElementsOf(expected);
      } finally {
        admin.rollback();
      }
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"app_worker", "app_seal"})
  void runtimeRolesReadEveryColumnButTheLeaseToken(String role) throws SQLException {
    UUID job = insertJob(nextType(), "running", UUID.randomUUID());
    try (Connection connection = database.connectAs(role)) {
      connection.setAutoCommit(false);
      assertPermissionDenied(connection, "SELECT lease_token FROM public.job WHERE id = ?", job);
      assertPermissionDenied(connection, "SELECT * FROM public.job WHERE id = ?", job);
      assertPermissionDenied(
          connection, "SELECT count(*) FROM public.job WHERE lease_token IS NOT NULL", null);

      openContext(connection, OWN);
      try (PreparedStatement statement =
          connection.prepareStatement(
              "SELECT "
                  + String.join(", ", READABLE_BY_WORKERS)
                  + " FROM public.job WHERE id = ?")) {
        statement.setObject(1, job);
        try (ResultSet result = statement.executeQuery()) {
          assertThat(result.next()).isTrue();
          assertThat(result.getString("status")).isEqualTo("running");
        }
      }
      connection.rollback();
    }
  }

  // Ataque do gate

  /**
   * O worker B reivindica o job (tentativa 1). O worker A, no contexto da conta do job, tenta mexer
   * no lease por SQL, ler o token e chamar as funções de transição com token errado, aleatório ou
   * nulo. Nada muda, e a nova reivindicação de A não devolve o job.
   */
  @Test
  void workerWithArbitrarySqlInTheJobAccountCannotTakeTheJobOfAnotherWorker() throws SQLException {
    String type = nextType();
    UUID job = insertJob(type, "pending", null);
    Claim claimedByB;
    try (Connection workerB = database.connectAs("app_worker")) {
      claimedByB = claimOne(workerB, type);
    }
    assertThat(claimedByB.id()).isEqualTo(job);
    assertThat(claimedByB.attempt()).isEqualTo(1);
    JobRow before = row(job);

    try (Connection workerA = database.connectAs("app_worker")) {
      workerA.setAutoCommit(false);
      for (String update :
          List.of(
              "UPDATE public.job SET lease_until = clock_timestamp() - interval '1 hour'"
                  + " WHERE id = ?",
              "UPDATE public.job SET status = 'pending' WHERE id = ?",
              "UPDATE public.job SET run_at = clock_timestamp() - interval '1 hour' WHERE id = ?",
              "UPDATE public.job SET status = 'pending', lease_until = NULL,"
                  + " run_at = clock_timestamp() WHERE id = ?")) {
        openContext(workerA, OWN);
        assertPermissionDenied(workerA, update, job);
        workerA.rollback();
      }
      openContext(workerA, OWN);
      assertPermissionDenied(workerA, "SELECT lease_token FROM public.job WHERE id = ?", job);
      workerA.rollback();

      for (UUID wrong : new UUID[] {UUID.randomUUID(), null}) {
        assertThat(complete(workerA, OWN, job, wrong)).isFalse();
        assertThat(reschedule(workerA, OWN, job, wrong, "1 second")).isFalse();
        assertThat(fail(workerA, OWN, job, wrong)).isFalse();
      }

      assertThat(claim(workerA, type)).isEmpty();
    }

    JobRow after = row(job);
    assertThat(after).isEqualTo(before);
    assertThat(after.status()).isEqualTo("running");
    assertThat(after.attempts()).isEqualTo(1);
    assertThat(after.leaseToken()).isEqualTo(claimedByB.token());
  }

  @Test
  void tokenOfAPreviousClaimNoLongerChangesTheJob() throws SQLException {
    String type = nextType();
    UUID job = insertJob(type, "pending", null);
    try (Connection worker = database.connectAs("app_worker")) {
      Claim first = claimOne(worker, type);
      expireLease(job);
      Claim second = claimOne(worker, type);
      assertThat(second.attempt()).isEqualTo(2);
      assertThat(second.token()).isNotEqualTo(first.token());
      JobRow running = row(job);

      assertThat(complete(worker, OWN, job, first.token())).isFalse();
      assertThat(reschedule(worker, OWN, job, first.token(), "1 second")).isFalse();
      assertThat(fail(worker, OWN, job, first.token())).isFalse();
      assertThat(row(job)).isEqualTo(running);

      assertThat(complete(worker, OWN, job, second.token())).isTrue();
      assertThat(row(job).status()).isEqualTo("done");
    }
  }

  // Funções de transição

  @Test
  void completeEndsTheJobAndTheTokenStopsWorking() throws SQLException {
    UUID token = UUID.randomUUID();
    UUID job = insertJob(nextType(), "running", token);
    Instant finishedAt = Instant.parse("2026-03-02T12:34:56Z");
    try (Connection worker = database.connectAs("app_worker")) {
      assertThat(
              call(worker, OWN, "SELECT public.complete_job(?, ?, ?)", job, token, utc(finishedAt)))
          .isTrue();
      JobRow done = row(job);
      assertThat(done.status()).isEqualTo("done");
      assertThat(done.leaseUntil()).isNull();
      assertThat(done.leaseToken()).isNull();
      assertThat(done.lastError()).isNull();
      assertThat(done.finishedAt()).isEqualTo(finishedAt);

      assertThat(complete(worker, OWN, job, token)).isFalse();
      assertThat(reschedule(worker, OWN, job, token, "1 second")).isFalse();
      assertThat(fail(worker, OWN, job, token)).isFalse();
      assertThat(row(job)).isEqualTo(done);
    }
  }

  @Test
  void rescheduleUsesTheDatabaseClockAndTheTokenStopsWorking() throws SQLException {
    UUID token = UUID.randomUUID();
    UUID job = insertJob(nextType(), "running", token);
    try (Connection worker = database.connectAs("app_seal")) {
      Instant before = databaseNow();
      assertThat(reschedule(worker, OWN, job, token, "10 minutes")).isTrue();
      Instant after = databaseNow();
      JobRow pending = row(job);
      assertThat(pending.status()).isEqualTo("pending");
      assertThat(pending.runAt())
          .isBetween(before.plus(Duration.ofMinutes(10)), after.plus(Duration.ofMinutes(10)));
      assertThat(pending.leaseUntil()).isNull();
      assertThat(pending.leaseToken()).isNull();
      assertThat(pending.lastError()).isEqualTo("java.lang.IllegalStateException");
      assertThat(pending.attempts()).isEqualTo(1);

      assertThat(reschedule(worker, OWN, job, token, "1 second")).isFalse();
      assertThat(complete(worker, OWN, job, token)).isFalse();
      assertThat(row(job)).isEqualTo(pending);
    }
  }

  @Test
  void failEndsTheJobAndTheTokenStopsWorking() throws SQLException {
    UUID token = UUID.randomUUID();
    UUID job = insertJob(nextType(), "running", token);
    try (Connection worker = database.connectAs("app_worker")) {
      assertThat(fail(worker, OWN, job, token)).isTrue();
      JobRow failed = row(job);
      assertThat(failed.status()).isEqualTo("failed");
      assertThat(failed.leaseUntil()).isNull();
      assertThat(failed.leaseToken()).isNull();
      assertThat(failed.lastError()).isEqualTo("java.lang.IllegalStateException");
      assertThat(failed.finishedAt()).isNotNull();

      assertThat(fail(worker, OWN, job, token)).isFalse();
      assertThat(complete(worker, OWN, job, token)).isFalse();
      assertThat(row(job)).isEqualTo(failed);
    }
  }

  /**
   * Intervalos cujo instante resultante sai da janela de agora a agora mais 24 horas, em qualquer
   * data. Os de sinal misto passam pela comparação de intervalos (mês de 30 dias, ano de 360) com
   * valor entre zero e 1 dia, mas a soma pelo calendário leva o instante a dias ou anos de
   * distância, para o futuro ou para o passado.
   */
  static Stream<String> intervalsOutsideTheWindow() {
    return Stream.of(
        "0 seconds",
        "-1 second",
        "1 day 1 second",
        "25 hours",
        "24 hours 1 microsecond",
        "NULL",
        "100 years -35999 days",
        "-100 years 36001 days",
        "1000 years -359999 days",
        "-12 mons 361 days",
        "1 year -359 days",
        "-1 year 361 days",
        "infinity",
        "-infinity",
        "178000000 years",
        "-178000000 years");
  }

  /**
   * Intervalos em meses de sinal misto. O instante resultante depende do mês corrente (28 a 31
   * dias); o teste não fixa a decisão, só que o instante nunca sai da janela.
   */
  static Stream<String> calendarDependentIntervals() {
    return Stream.of(
        "1 mon -29 days",
        "-1 mon 31 days",
        "1 mon -30 days",
        "-1 mon 30 days",
        "1 mon -28 days",
        "1 second",
        "24 hours",
        "1 day");
  }

  @ParameterizedTest
  @MethodSource("intervalsOutsideTheWindow")
  void rescheduleRefusesADelayOutsideTheLimitWithoutChangingTheJob(String delay)
      throws SQLException {
    UUID token = UUID.randomUUID();
    UUID job = insertJob(nextType(), "running", token);
    JobRow before = row(job);
    try (Connection worker = database.connectAs("app_worker")) {
      assertThatThrownBy(() -> reschedule(worker, OWN, job, token, delay))
          .isInstanceOfSatisfying(
              PSQLException.class,
              error -> {
                assertThat(error.getSQLState()).isEqualTo("JQ002");
                assertNoTenantDataIn(error, token);
              })
          .hasMessageContaining("invalid reschedule delay");
    }
    assertThat(row(job)).isEqualTo(before);
  }

  @ParameterizedTest
  @MethodSource("calendarDependentIntervals")
  void rescheduledRunAtNeverLeavesTheWindowOfTheNextDay(String delay) throws SQLException {
    UUID token = UUID.randomUUID();
    UUID job = insertJob(nextType(), "running", token);
    JobRow before = row(job);
    try (Connection worker = database.connectAs("app_worker")) {
      Instant start = databaseNow();
      boolean accepted;
      try {
        accepted = reschedule(worker, OWN, job, token, delay);
      } catch (PSQLException refused) {
        assertThat(refused.getSQLState()).isEqualTo("JQ002");
        assertThat(row(job)).isEqualTo(before);
        return;
      }
      Instant end = databaseNow();
      assertThat(accepted).isTrue();
      assertThat(row(job).runAt()).isAfter(start).isBeforeOrEqualTo(end.plus(Duration.ofHours(24)));
    }
  }

  /**
   * Outra sessão segura a linha do job por mais tempo que o atraso. A reschedule_job espera a trava
   * e só então lê o relógio: o run_at gravado fica depois do instante em que a linha foi liberada,
   * nunca no passado. A espera real é só a necessária para a ordem dos eventos; nenhuma asserção
   * depende de latência.
   */
  @Test
  void rescheduleThatWaitsForTheRowLockNeverWritesRunAtInThePast() throws Exception {
    UUID token = UUID.randomUUID();
    UUID job = insertJob(nextType(), "running", token);
    Duration delay = Duration.ofSeconds(1);
    ExecutorService pool = Executors.newSingleThreadExecutor();
    try (Connection holder = database.admin();
        Connection worker = database.connectAs("app_worker")) {
      holder.setAutoCommit(false);
      try (PreparedStatement lock =
          holder.prepareStatement("SELECT id FROM public.job WHERE id = ? FOR UPDATE")) {
        lock.setObject(1, job);
        lock.executeQuery().close();
      }
      int workerPid = backendPid(worker);
      Future<Boolean> rescheduled =
          pool.submit(() -> reschedule(worker, OWN, job, token, delay.toSeconds() + " second"));
      awaitLockWait(workerPid);
      // A trava dura mais que o atraso: com o relógio lido antes dela, o run_at ficaria no
      // passado na hora da gravação.
      Thread.sleep(delay.multipliedBy(2).toMillis());
      Instant released = databaseNow();
      holder.rollback();

      assertThat(rescheduled.get(30, TimeUnit.SECONDS)).isTrue();
      assertThat(row(job).runAt()).isAfter(released.plus(delay));
    } finally {
      pool.shutdownNow();
    }
  }

  @Test
  void rescheduleAcceptsADelayOfExactlyOneDay() throws SQLException {
    UUID token = UUID.randomUUID();
    UUID job = insertJob(nextType(), "running", token);
    try (Connection worker = database.connectAs("app_worker")) {
      assertThat(reschedule(worker, OWN, job, token, "1 day")).isTrue();
    }
    assertThat(row(job).status()).isEqualTo("pending");
  }

  @Test
  void errorMessagesOfTheFunctionsCarryNoTenantDataNorToken() throws SQLException {
    UUID token = UUID.randomUUID();
    UUID job = insertJob(nextType(), "running", token);
    String longError = "x".repeat(501);
    try (Connection worker = database.connectAs("app_worker")) {
      List<String> calls =
          List.of(
              "SELECT public.complete_job(?, ?, NULL)",
              "SELECT public.fail_job(?, ?, NULL, 'error')",
              "SELECT public.fail_job(?, ?, clock_timestamp(), '" + longError + "')",
              "SELECT public.reschedule_job(?, ?, interval '1 minute', '" + longError + "')");
      for (String sql : calls) {
        assertThatThrownBy(() -> call(worker, OWN, sql, job, token))
            .as(sql)
            .isInstanceOfSatisfying(
                PSQLException.class,
                error -> {
                  assertThat(error.getSQLState()).isEqualTo("JQ002");
                  assertNoTenantDataIn(error, token);
                });
      }
    }
    assertThat(row(job).status()).isEqualTo("running");
  }

  // Lease da reivindicação

  @ParameterizedTest
  @MethodSource("intervalsOutsideTheWindow")
  void claimRefusesALeaseOutsideTheLimitWithoutTakingTheJob(String lease) throws SQLException {
    String type = nextType();
    UUID job = insertJob(type, "pending", null);
    JobRow before = row(job);
    try (Connection worker = database.connectAs("app_worker")) {
      assertThatThrownBy(() -> claimWithLease(worker, type, lease))
          .isInstanceOfSatisfying(
              PSQLException.class, error -> assertThat(error.getSQLState()).isEqualTo("JQ001"))
          .hasMessageContaining("invalid claim lease");
    }
    assertThat(row(job)).isEqualTo(before);
  }

  @ParameterizedTest
  @MethodSource("calendarDependentIntervals")
  void claimedLeaseNeverLeavesTheWindowOfTheNextDay(String lease) throws SQLException {
    String type = nextType();
    UUID job = insertJob(type, "pending", null);
    JobRow before = row(job);
    try (Connection worker = database.connectAs("app_worker")) {
      Instant start = databaseNow();
      List<Claim> claims;
      try {
        claims = claimWithLease(worker, type, lease);
      } catch (PSQLException refused) {
        assertThat(refused.getSQLState()).isEqualTo("JQ001");
        assertThat(row(job)).isEqualTo(before);
        return;
      }
      Instant end = databaseNow();
      assertThat(claims).extracting(Claim::id).containsExactly(job);
      assertThat(row(job).leaseUntil())
          .isAfter(start)
          .isBeforeOrEqualTo(end.plus(Duration.ofHours(24)));
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"1 second", "24 hours", "1 day"})
  void claimAcceptsALeaseUpToOneDay(String lease) throws SQLException {
    String type = nextType();
    UUID job = insertJob(type, "pending", null);
    try (Connection worker = database.connectAs("app_worker")) {
      assertThat(claimWithLease(worker, type, lease)).extracting(Claim::id).containsExactly(job);
    }
    assertThat(row(job).status()).isEqualTo("running");
  }

  /** Um job reivindicado com lease que já nasce vencido seria entregue de novo na hora. */
  @Test
  void leaseBornExpiredIsRefusedSoNoOtherWorkerTakesTheJobAtOnce() throws SQLException {
    String type = nextType();
    UUID job = insertJob(type, "pending", null);
    try (Connection first = database.connectAs("app_worker");
        Connection second = database.connectAs("app_seal")) {
      assertThatThrownBy(() -> claimWithLease(first, type, "-12 mons 361 days"))
          .hasMessageContaining("invalid claim lease");
      Claim claimed = claimOne(second, type);
      assertThat(claimed.attempt()).isEqualTo(1);
      assertThat(claim(first, type)).isEmpty();
    }
    assertThat(row(job).attempts()).isEqualTo(1);
  }

  // Contexto

  static Stream<Arguments> wrongContexts() {
    return Stream.of(
        Arguments.of("sem contexto", null),
        Arguments.of(
            "conta irmã", new Context("account", ENVIRONMENT, ORGANIZATION, SIBLING_ACCOUNT)),
        Arguments.of(
            "outra organização",
            new Context("account", ENVIRONMENT, OTHER_ORGANIZATION, OTHER_ACCOUNT)),
        Arguments.of("outro ambiente", new Context("account", "sandbox", ORGANIZATION, ACCOUNT)),
        Arguments.of(
            "escopo org da organização do job",
            new Context("org", ENVIRONMENT, ORGANIZATION, null)));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("wrongContexts")
  void transitionsWithTheRightTokenChangeNothingOutsideTheAccountOfTheJob(
      String description, @Nullable Context context) throws SQLException {
    UUID token = UUID.randomUUID();
    UUID job = insertJob(nextType(), "running", token);
    JobRow before = row(job);
    try (Connection worker = database.connectAs("app_worker")) {
      assertThat(complete(worker, context, job, token)).isFalse();
      assertThat(reschedule(worker, context, job, token, "1 second")).isFalse();
      assertThat(fail(worker, context, job, token)).isFalse();
      assertThat(row(job)).isEqualTo(before);

      // Controle positivo: o mesmo token, no contexto da conta do job, conclui.
      assertThat(complete(worker, OWN, job, token)).isTrue();
    }
  }

  /** Sem a exigência de escopo account, o escopo org veria a linha pela política. */
  @Test
  void orgScopeSeesTheJobSoOnlyTheScopeCheckRefusesTheTransition() throws SQLException {
    UUID job = insertJob(nextType(), "running", UUID.randomUUID());
    try (Connection worker = database.connectAs("app_worker")) {
      worker.setAutoCommit(false);
      openContext(worker, new Context("org", ENVIRONMENT, ORGANIZATION, null));
      assertThat(strings(worker, "SELECT status FROM public.job WHERE id = '" + job + "'"))
          .containsExactly("running");
      worker.rollback();
    }
  }

  // Quem executa

  static Stream<Arguments> functionsAndOutsiders() {
    List<String> calls =
        List.of(
            "SELECT * FROM public.claim_jobs('test.outsider', 1, interval '1 minute')",
            "SELECT public.complete_job(gen_random_uuid(), gen_random_uuid(), clock_timestamp())",
            "SELECT public.reschedule_job(gen_random_uuid(), gen_random_uuid(),"
                + " interval '1 minute', 'error')",
            "SELECT public.fail_job(gen_random_uuid(), gen_random_uuid(), clock_timestamp(),"
                + " 'error')",
            "SELECT public.release_job(gen_random_uuid(), gen_random_uuid())");
    return Stream.of("app_api", "app_validator", "app_migrator", "PUBLIC")
        .flatMap(role -> calls.stream().map(call -> Arguments.of(role, call)));
  }

  @ParameterizedTest(name = "{0}: {1}")
  @MethodSource("functionsAndOutsiders")
  void rolesWithoutExecuteAreRefused(String role, String call) throws SQLException {
    if (role.equals("PUBLIC")) {
      // Papel sem grant nenhum: só teria o que PUBLIC tem.
      try (Connection admin = database.admin()) {
        admin.setAutoCommit(false);
        try (Statement statement = admin.createStatement()) {
          statement.execute("CREATE ROLE bait_public NOLOGIN");
          statement.execute("SET LOCAL ROLE bait_public");
          assertThatThrownBy(() -> statement.executeQuery(call))
              .hasMessageContaining("permission denied for function");
        } finally {
          admin.rollback();
        }
      }
      return;
    }
    try (Connection connection = database.connectAs(role);
        Statement statement = connection.createStatement()) {
      assertThatThrownBy(() -> statement.executeQuery(call))
          .hasMessageContaining("permission denied for function");
    }
  }

  // Token

  @Test
  void eachClaimWritesANewRandomVersionFourToken() throws SQLException {
    String type = nextType();
    for (int index = 0; index < 20; index++) {
      insertJob(type, "pending", null);
    }
    Set<UUID> tokens = new HashSet<>();
    try (Connection worker = database.connectAs("app_seal")) {
      List<Claim> claims = claim(worker, type);
      assertThat(claims).hasSize(10);
      for (Claim claim : claims) {
        assertThat(claim.token().version()).isEqualTo(4);
        assertThat(claim.token().variant()).isEqualTo(2);
        assertThat(row(claim.id()).leaseToken()).isEqualTo(claim.token());
        tokens.add(claim.token());
      }
      List<Claim> again = claim(worker, type);
      assertThat(again).hasSize(10);
      for (Claim claim : again) {
        tokens.add(claim.token());
      }
    }
    assertThat(tokens).hasSize(20);
  }

  @Test
  void claimReturnsOnlyTheJobTheTenantTheAttemptAndTheToken() throws SQLException {
    String type = nextType();
    insertJob(type, "pending", null);
    try (Connection worker = database.connectAs("app_worker");
        PreparedStatement statement =
            worker.prepareStatement("SELECT * FROM public.claim_jobs(?, 1, interval '1 minute')")) {
      statement.setString(1, type);
      try (ResultSet result = statement.executeQuery()) {
        List<String> columns = new ArrayList<>();
        for (int index = 1; index <= result.getMetaData().getColumnCount(); index++) {
          columns.add(result.getMetaData().getColumnName(index));
        }
        assertThat(columns)
            .containsExactly(
                "job_id", "organization_id", "account_id", "environment", "attempt", "lease_token");
        assertThat(result.next()).isTrue();
      }
    }
  }

  // Injeção nos parâmetros

  @Test
  void textParametersAreValuesAndNeverSql() throws SQLException {
    String type = nextType();
    UUID pending = insertJob(type, "pending", null);
    UUID token = UUID.randomUUID();
    UUID running = insertJob(nextType(), "running", token);
    UUID bystander = insertJob(nextType(), "running", UUID.randomUUID());
    String injected = "'); UPDATE public.job SET status = 'done' WHERE true; --";
    try (Connection worker = database.connectAs("app_worker")) {
      assertThat(claim(worker, type + "' OR '1'='1")).isEmpty();
      assertThat(claim(worker, "x'; UPDATE public.job SET status = 'pending'; --")).isEmpty();
      assertThat(
              call(
                  worker,
                  OWN,
                  "SELECT public.reschedule_job(?, ?, make_interval(secs => 60), ?)",
                  running,
                  token,
                  injected))
          .isTrue();
      assertThatThrownBy(() ->
              call(
                  worker,
                  OWN,
                  "SELECT public.reschedule_job(?, ?, ?::interval, 'error')",
                  bystander,
                  token,
                  "1 minute'); UPDATE public.job SET status = 'done'; --"))
          .isInstanceOf(PSQLException.class)
          .hasMessageContaining("invalid input syntax for type interval");
    }
    assertThat(row(pending).status()).isEqualTo("pending");
    assertThat(row(running).lastError()).isEqualTo(injected);
    assertThat(row(running).status()).isEqualTo("pending");
    assertThat(row(bystander).status()).isEqualTo("running");
  }

  // Apoio

  record Context(String scope, String environment, UUID organizationId, @Nullable UUID accountId) {}

  record Claim(UUID id, int attempt, UUID token) {}

  record JobRow(
      String status,
      int attempts,
      @Nullable Instant runAt,
      @Nullable Instant leaseUntil,
      @Nullable UUID leaseToken,
      @Nullable String lastError,
      @Nullable Instant finishedAt) {}

  private static String nextType() {
    return "test.transition-" + SEQUENCE.incrementAndGet();
  }

  private static List<Claim> claim(Connection worker, String type) throws SQLException {
    List<Claim> claims = new ArrayList<>();
    try (PreparedStatement statement =
        worker.prepareStatement(
            "SELECT job_id, attempt, lease_token FROM public.claim_jobs(?, 10, ?::interval)")) {
      statement.setString(1, type);
      statement.setString(2, LEASE.toSeconds() + " seconds");
      try (ResultSet result = statement.executeQuery()) {
        while (result.next()) {
          claims.add(
              new Claim(
                  result.getObject(1, UUID.class),
                  result.getInt(2),
                  result.getObject(3, UUID.class)));
        }
      }
    }
    if (!worker.getAutoCommit()) {
      worker.commit();
    }
    return claims;
  }

  private static int backendPid(Connection connection) throws SQLException {
    try (Statement statement = connection.createStatement();
        ResultSet result = statement.executeQuery("SELECT pg_backend_pid()")) {
      result.next();
      return result.getInt(1);
    }
  }

  /** Espera a sessão do processo {@code pid} ficar parada numa trava. */
  private static void awaitLockWait(int pid) throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
    try (Connection admin = database.admin();
        PreparedStatement statement =
            admin.prepareStatement(
                "SELECT wait_event_type = 'Lock' FROM pg_catalog.pg_stat_activity WHERE pid = ?")) {
      statement.setInt(1, pid);
      while (System.nanoTime() < deadline) {
        try (ResultSet result = statement.executeQuery()) {
          if (result.next() && result.getBoolean(1)) {
            return;
          }
        }
        Thread.sleep(20);
      }
    }
    throw new AssertionError("the reschedule call did not wait for the row lock");
  }

  /** Reivindica com o lease escrito como literal de intervalo ({@code NULL} vira nulo). */
  private static List<Claim> claimWithLease(Connection worker, String type, String lease)
      throws SQLException {
    String interval = lease.equals("NULL") ? "NULL::interval" : "interval '" + lease + "'";
    List<Claim> claims = new ArrayList<>();
    try (PreparedStatement statement =
        worker.prepareStatement(
            "SELECT job_id, attempt, lease_token FROM public.claim_jobs(?, 10, "
                + interval
                + ")")) {
      statement.setString(1, type);
      try (ResultSet result = statement.executeQuery()) {
        while (result.next()) {
          claims.add(
              new Claim(
                  result.getObject(1, UUID.class),
                  result.getInt(2),
                  result.getObject(3, UUID.class)));
        }
      }
    }
    return claims;
  }

  private static Claim claimOne(Connection worker, String type) throws SQLException {
    List<Claim> claims = claim(worker, type);
    assertThat(claims).hasSize(1);
    return claims.getFirst();
  }

  private static boolean complete(
      Connection worker, @Nullable Context context, UUID job, @Nullable UUID token)
      throws SQLException {
    return call(worker, context, "SELECT public.complete_job(?, ?, clock_timestamp())", job, token);
  }

  private static boolean reschedule(
      Connection worker, @Nullable Context context, UUID job, @Nullable UUID token, String delay)
      throws SQLException {
    String interval = delay.equals("NULL") ? "NULL::interval" : "interval '" + delay + "'";
    return call(
        worker,
        context,
        "SELECT public.reschedule_job(?, ?, " + interval + ", 'java.lang.IllegalStateException')",
        job,
        token);
  }

  private static boolean fail(
      Connection worker, @Nullable Context context, UUID job, @Nullable UUID token)
      throws SQLException {
    return call(
        worker,
        context,
        "SELECT public.fail_job(?, ?, clock_timestamp(), 'java.lang.IllegalStateException')",
        job,
        token);
  }

  /** Abre o contexto, se houver, chama a função numa transação própria e a confirma. */
  private static boolean call(
      Connection worker, @Nullable Context context, String sql, @Nullable Object... arguments)
      throws SQLException {
    worker.setAutoCommit(false);
    try {
      if (context != null) {
        openContext(worker, context);
      }
      boolean changed;
      try (PreparedStatement statement = worker.prepareStatement(sql)) {
        for (int index = 0; index < arguments.length; index++) {
          statement.setObject(index + 1, arguments[index]);
        }
        try (ResultSet result = statement.executeQuery()) {
          assertThat(result.next()).isTrue();
          changed = result.getBoolean(1);
        }
      }
      worker.commit();
      return changed;
    } catch (SQLException | RuntimeException e) {
      worker.rollback();
      throw e;
    } finally {
      worker.setAutoCommit(true);
    }
  }

  private static void openContext(Connection connection, Context context) throws SQLException {
    try (PreparedStatement statement =
        connection.prepareStatement("SELECT public.open_tenant_context(?, ?, ?, ?)")) {
      statement.setString(1, context.scope());
      statement.setString(2, context.environment());
      statement.setObject(3, context.organizationId());
      statement.setObject(4, context.accountId());
      statement.executeQuery().close();
    }
  }

  private static void assertPermissionDenied(
      Connection connection, String sql, @Nullable UUID parameter) throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      if (parameter != null) {
        statement.setObject(1, parameter);
      }
      assertThatThrownBy(statement::execute)
          .as(sql)
          .hasMessageContaining("permission denied for table job");
    }
    connection.rollback();
  }

  private static void assertNoTenantDataIn(PSQLException error, UUID token) {
    String text =
        error.getMessage()
            + " "
            + (error.getServerErrorMessage() == null
                ? ""
                : error.getServerErrorMessage().toString());
    for (UUID value : List.of(ORGANIZATION, ACCOUNT, token)) {
      assertThat(text).doesNotContain(value.toString());
    }
    assertThat(text).doesNotContain(ENVIRONMENT);
  }

  /** Grava um job como administrador: pendente vencido, ou em execução com lease e token. */
  private static UUID insertJob(String type, String status, @Nullable UUID token)
      throws SQLException {
    UUID id = UUID.randomUUID();
    try (Connection admin = database.admin();
        PreparedStatement statement =
            admin.prepareStatement(
                """
                INSERT INTO public.job
                  (id, organization_id, account_id, environment, type, max_attempts, run_at,
                   created_at, status, attempts, lease_until, lease_token)
                VALUES (?, ?, ?, ?, ?, 3, clock_timestamp() - interval '1 minute',
                        clock_timestamp(), ?, ?,
                        CASE WHEN ? = 'running'
                             THEN clock_timestamp() + interval '5 minutes' END, ?)
                """)) {
      statement.setObject(1, id);
      statement.setObject(2, ORGANIZATION);
      statement.setObject(3, ACCOUNT);
      statement.setString(4, ENVIRONMENT);
      statement.setString(5, type);
      statement.setString(6, status);
      statement.setInt(7, "running".equals(status) ? 1 : 0);
      statement.setString(8, status);
      statement.setObject(9, token);
      statement.executeUpdate();
    }
    return id;
  }

  /** Lease vencido pelo relógio do banco, gravado pelo administrador. */
  private static void expireLease(UUID job) throws SQLException {
    try (Connection admin = database.admin();
        PreparedStatement statement =
            admin.prepareStatement(
                "UPDATE public.job SET lease_until = clock_timestamp() - interval '1 second'"
                    + " WHERE id = ? AND status = 'running'")) {
      statement.setObject(1, job);
      assertThat(statement.executeUpdate()).isEqualTo(1);
    }
  }

  private static JobRow row(UUID id) throws SQLException {
    try (Connection admin = database.admin();
        PreparedStatement statement =
            admin.prepareStatement(
                "SELECT status, attempts, run_at, lease_until, lease_token, last_error,"
                    + " finished_at FROM public.job WHERE id = ?")) {
      statement.setObject(1, id);
      try (ResultSet result = statement.executeQuery()) {
        assertThat(result.next()).isTrue();
        return new JobRow(
            result.getString(1),
            result.getInt(2),
            instant(result, 3),
            instant(result, 4),
            result.getObject(5, UUID.class),
            result.getString(6),
            instant(result, 7));
      }
    }
  }

  private static Instant databaseNow() throws SQLException {
    try (Connection admin = database.admin();
        Statement statement = admin.createStatement();
        ResultSet result = statement.executeQuery("SELECT clock_timestamp()")) {
      result.next();
      return instant(result, 1);
    }
  }

  private static @Nullable Instant instant(ResultSet result, int column) throws SQLException {
    OffsetDateTime value = result.getObject(column, OffsetDateTime.class);
    return value == null ? null : value.toInstant();
  }

  private static OffsetDateTime utc(Instant instant) {
    return instant.atOffset(ZoneOffset.UTC);
  }

  private static List<String> strings(Connection connection, String sql) throws SQLException {
    List<String> values = new ArrayList<>();
    try (Statement statement = connection.createStatement();
        ResultSet result = statement.executeQuery(sql)) {
      while (result.next()) {
        values.add(result.getString(1));
      }
    }
    return values;
  }
}
