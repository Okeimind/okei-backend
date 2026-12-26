package io.github.okeimind.ops.jobs;

import static org.assertj.core.api.Assertions.assertThat;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.github.okeimind.db.MigratedPostgres;
import io.github.okeimind.db.TenantFixtures;
import io.github.okeimind.ops.JobPayload;
import io.github.okeimind.ops.JobQueue;
import io.github.okeimind.ops.JobTenant;
import io.github.okeimind.ops.TypedJobHandler;
import io.github.okeimind.ops.internal.jobs.Backoff;
import io.github.okeimind.ops.internal.jobs.JdbcJobQueue;
import io.github.okeimind.ops.internal.jobs.JobRunner;
import io.github.okeimind.ops.internal.jobs.JobStore;
import io.github.okeimind.shared.UuidV7Generator;
import io.github.okeimind.tenancy.TenantContext;
import io.github.okeimind.tenancy.TenantScope;
import io.github.okeimind.tenancy.internal.JdbcTenantContext;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Banco dos testes do modo de três fases: as migrações reais, uma conta e a tabela de teste {@code
 * phases_test.challenge}, em que o tratador de teste grava o HMAC do valor e o aceite. A tabela tem
 * a política padrão de tenant, e o worker só altera as três colunas que o tratador grava.
 *
 * <p>O worker é o {@link JobRunner} real sobre um pool de {@code app_worker}. A fila decide o lease
 * pelo relógio do banco; {@link #rewind} faz o tempo passar sem espera.
 */
final class PhasedJobs implements AutoCloseable {

  static final Duration LEASE = Duration.ofSeconds(60);
  static final Duration BACKOFF = Duration.ofSeconds(10);
  static final int MAX_ATTEMPTS = 5;
  static final int BATCH = 10;
  static final Clock CLOCK = new MutableClock(Instant.parse("2026-03-02T12:00:00.500Z"));

  private static final JobTenant TENANT =
      new JobTenant(UUID.randomUUID(), UUID.randomUUID(), "production");

  private final MigratedPostgres database;
  private final HikariDataSource api;
  private final TenantContext apiTenants;
  private final JobQueue queue;
  private final List<HikariDataSource> pools = new ArrayList<>();

  PhasedJobs(PostgreSQLContainer container) throws SQLException {
    database = MigratedPostgres.migrate(container);
    try (Connection admin = database.admin()) {
      TenantFixtures.createOrganization(
          admin, TENANT.organizationId(), "organization", CLOCK.instant());
      TenantFixtures.createAccount(
          admin,
          TENANT.accountId(),
          TENANT.organizationId(),
          TENANT.environment(),
          "account",
          CLOCK.instant());
      createChallengeTable(admin);
    }
    api = pool(container.getJdbcUrl(), "app_api", database.passwordOf("app_api"), 1);
    apiTenants = new JdbcTenantContext(api, new DataSourceTransactionManager(api));
    queue = new JdbcJobQueue(new JobStore(api), new UuidV7Generator(CLOCK), CLOCK, MAX_ATTEMPTS);
  }

  String jdbcUrl() {
    return database.container().getJdbcUrl();
  }

  String workerPassword() throws SQLException {
    return database.passwordOf("app_worker");
  }

  Connection admin() throws SQLException {
    return database.admin();
  }

  HikariDataSource workerPool(int size) throws SQLException {
    HikariDataSource pool = pool(jdbcUrl(), "app_worker", workerPassword(), size);
    pools.add(pool);
    return pool;
  }

  static HikariDataSource pool(String url, String role, String password, int size) {
    HikariConfig config = new HikariConfig();
    config.setJdbcUrl(url);
    config.setUsername(role);
    config.setPassword(password);
    config.setMaximumPoolSize(size);
    return new HikariDataSource(config);
  }

  static JobRunner runner(DataSource worker, TypedJobHandler handler) {
    return runner(worker, List.of(handler));
  }

  static JobRunner runner(DataSource worker, List<TypedJobHandler> handlers) {
    return runner(new JobStore(worker), worker, handlers);
  }

  static JobRunner runner(JobStore store, DataSource worker, List<TypedJobHandler> handlers) {
    return runner(store, worker, handlers, BATCH);
  }

  static JobRunner runner(
      JobStore store, DataSource worker, List<TypedJobHandler> handlers, int batch) {
    return new JobRunner(
        store,
        new JdbcTenantContext(worker, new DataSourceTransactionManager(worker)),
        handlers,
        CLOCK,
        new Backoff(BACKOFF, Duration.ofHours(1), 0.0, () -> 0.0),
        batch,
        LEASE);
  }

  /** Job com o desafio pendente que o tratador lê do payload. */
  record Enqueued(UUID job, UUID challenge) {}

  Enqueued enqueue(String type) throws SQLException {
    UUID challenge = UUID.randomUUID();
    try (Connection admin = database.admin();
        PreparedStatement statement =
            admin.prepareStatement(
                "INSERT INTO phases_test.challenge"
                    + " (id, organization_id, account_id, environment) VALUES (?, ?, ?, ?)")) {
      statement.setObject(1, challenge);
      statement.setObject(2, TENANT.organizationId());
      statement.setObject(3, TENANT.accountId());
      statement.setString(4, TENANT.environment());
      statement.executeUpdate();
    }
    UUID job =
        apiTenants.call(
            TenantScope.account(TENANT.environment(), TENANT.organizationId(), TENANT.accountId()),
            status -> queue.enqueue(TENANT, type, JobPayload.of(Map.of("challengeId", challenge))));
    return new Enqueued(job, challenge);
  }

  record JobRow(
      String status,
      int attempts,
      Instant runAt,
      @Nullable Instant leaseUntil,
      @Nullable String lastError) {}

  JobRow job(UUID id) throws SQLException {
    try (Connection admin = database.admin();
        PreparedStatement statement =
            admin.prepareStatement(
                "SELECT status, attempts, run_at, lease_until, last_error"
                    + " FROM public.job WHERE id = ?")) {
      statement.setObject(1, id);
      try (ResultSet result = statement.executeQuery()) {
        assertThat(result.next()).isTrue();
        OffsetDateTime lease = result.getObject(4, OffsetDateTime.class);
        return new JobRow(
            result.getString(1),
            result.getInt(2),
            result.getObject(3, OffsetDateTime.class).toInstant(),
            lease == null ? null : lease.toInstant(),
            result.getString(5));
      }
    }
  }

  /** Devolve o job com o token da linha, lido como administrador, por outra conexão do worker. */
  boolean releaseWithTheRightToken(UUID job) throws SQLException {
    UUID token;
    try (Connection admin = database.admin();
        PreparedStatement statement =
            admin.prepareStatement("SELECT lease_token FROM public.job WHERE id = ?")) {
      statement.setObject(1, job);
      try (ResultSet result = statement.executeQuery()) {
        assertThat(result.next()).isTrue();
        token = result.getObject(1, UUID.class);
      }
    }
    try (Connection worker = database.connectAs("app_worker")) {
      worker.setAutoCommit(false);
      try (PreparedStatement context =
              worker.prepareStatement("SELECT public.open_tenant_context('account', ?, ?, ?)");
          PreparedStatement release = worker.prepareStatement("SELECT public.release_job(?, ?)")) {
        context.setString(1, TENANT.environment());
        context.setObject(2, TENANT.organizationId());
        context.setObject(3, TENANT.accountId());
        context.executeQuery().close();
        release.setObject(1, job);
        release.setObject(2, token);
        try (ResultSet result = release.executeQuery()) {
          result.next();
          boolean released = result.getBoolean(1);
          worker.commit();
          return released;
        }
      }
    }
  }

  /** {@code recordedBy} é a tentativa que gravou o resultado, e zero quando ninguém gravou. */
  record Challenge(String status, byte @Nullable [] hmac, int recordedBy) {}

  Challenge challenge(UUID id) throws SQLException {
    try (Connection admin = database.admin();
        PreparedStatement statement =
            admin.prepareStatement(
                "SELECT status, hmac, coalesce(recorded_by, 0)"
                    + " FROM phases_test.challenge WHERE id = ?")) {
      statement.setObject(1, id);
      try (ResultSet result = statement.executeQuery()) {
        assertThat(result.next()).isTrue();
        return new Challenge(result.getString(1), result.getBytes(2), result.getInt(3));
      }
    }
  }

  Instant databaseNow() throws SQLException {
    try (Connection admin = database.admin();
        Statement statement = admin.createStatement();
        ResultSet result = statement.executeQuery("SELECT clock_timestamp()")) {
      result.next();
      return result.getObject(1, OffsetDateTime.class).toInstant();
    }
  }

  /** Simula a passagem do tempo para o banco, como no teste da fila. */
  void rewind(UUID job, Duration elapsed) throws SQLException {
    try (Connection admin = database.admin();
        PreparedStatement statement =
            admin.prepareStatement(
                "UPDATE public.job SET run_at = run_at - make_interval(secs => ?),"
                    + " lease_until = lease_until - make_interval(secs => ?) WHERE id = ?")) {
      statement.setDouble(1, elapsed.toMillis() / 1000.0);
      statement.setDouble(2, elapsed.toMillis() / 1000.0);
      statement.setObject(3, job);
      assertThat(statement.executeUpdate()).isEqualTo(1);
    }
  }

  /** Espera uma sessão do {@code app_worker} ficar parada numa trava. */
  void awaitWorkerLockWait() throws SQLException, InterruptedException {
    long giveUp = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
    try (Connection admin = database.admin();
        Statement statement = admin.createStatement()) {
      while (System.nanoTime() < giveUp) {
        try (ResultSet result =
            statement.executeQuery(
                "SELECT EXISTS (SELECT FROM pg_catalog.pg_stat_activity"
                    + " WHERE usename = 'app_worker' AND wait_event_type = 'Lock')")) {
          result.next();
          if (result.getBoolean(1)) {
            return;
          }
        }
        Thread.sleep(10);
      }
    }
    throw new AssertionError("no worker session waited for a lock");
  }

  /** Sessões do {@code app_worker} com transação aberta, pelo catálogo do banco. */
  int workerTransactions() throws SQLException {
    try (Connection admin = database.admin();
        Statement statement = admin.createStatement();
        ResultSet result =
            statement.executeQuery(
                "SELECT count(*) FILTER (WHERE xact_start IS NOT NULL OR state <> 'idle'),"
                    + " count(*) FROM pg_catalog.pg_stat_activity"
                    + " WHERE usename = 'app_worker'")) {
      result.next();
      assertThat(result.getInt(2)).as("sessões do app_worker").isPositive();
      return result.getInt(1);
    }
  }

  /** Todas as linhas de todas as tabelas fora do catálogo do sistema, como texto. */
  String everyRow() throws SQLException {
    StringBuilder rows = new StringBuilder();
    try (Connection admin = database.admin();
        Statement tables = admin.createStatement();
        ResultSet table =
            tables.executeQuery(
                "SELECT format('%I.%I', table_schema, table_name) FROM information_schema.tables"
                    + " WHERE table_type = 'BASE TABLE'"
                    + " AND table_schema NOT IN ('pg_catalog', 'information_schema')")) {
      while (table.next()) {
        String name = table.getString(1);
        try (Statement statement = admin.createStatement();
            ResultSet row = statement.executeQuery("SELECT t::text FROM " + name + " t")) {
          while (row.next()) {
            rows.append(name).append(' ').append(row.getString(1)).append('\n');
          }
        }
      }
    }
    return rows.toString();
  }

  private static void createChallengeTable(Connection admin) throws SQLException {
    String policy =
        """
        NULLIF(current_setting('app.xact_id', true), '') = pg_current_xact_id_if_assigned()::text
        AND environment = NULLIF(current_setting('app.env', true), '')
        AND organization_id = NULLIF(current_setting('app.org_id', true), '')::uuid
        AND account_id = NULLIF(current_setting('app.account_id', true), '')::uuid
        """;
    try (Statement statement = admin.createStatement()) {
      statement.execute("CREATE SCHEMA phases_test");
      statement.execute(
          "CREATE TABLE phases_test.challenge (id uuid PRIMARY KEY, organization_id uuid NOT NULL,"
              + " account_id uuid NOT NULL, environment text NOT NULL,"
              + " status text NOT NULL DEFAULT 'pending', hmac bytea, recorded_by integer)");
      statement.execute("ALTER TABLE phases_test.challenge ENABLE ROW LEVEL SECURITY");
      statement.execute("ALTER TABLE phases_test.challenge FORCE ROW LEVEL SECURITY");
      statement.execute(
          "CREATE POLICY tenant_isolation ON phases_test.challenge USING ("
              + policy
              + ") WITH CHECK ("
              + policy
              + ")");
      statement.execute("GRANT USAGE ON SCHEMA phases_test TO app_worker");
      statement.execute(
          "GRANT SELECT, UPDATE (status, hmac, recorded_by) ON phases_test.challenge"
              + " TO app_worker");
    }
  }

  @Override
  public void close() {
    pools.forEach(HikariDataSource::close);
    api.close();
  }
}
