package io.github.okeimind.ops.jobs;

import static org.assertj.core.api.Assertions.assertThat;

import com.zaxxer.hikari.HikariDataSource;
import io.github.okeimind.db.MigratedPostgres;
import io.github.okeimind.db.TenantFixtures;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.jspecify.annotations.Nullable;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * As funções da fila chamadas por SQL, cada uma na conexão que o teste der. Duas contas da mesma
 * organização; o job é sempre da primeira. A preparação e a leitura usam uma conexão só de
 * administrador, para a carga não abrir uma conexão por job.
 */
final class QueueSessions implements AutoCloseable {

  static final UUID ORGANIZATION = UUID.randomUUID();
  static final UUID ACCOUNT = UUID.randomUUID();
  static final UUID SIBLING_ACCOUNT = UUID.randomUUID();
  static final String ENVIRONMENT = "production";

  private final MigratedPostgres database;
  private final Connection admin;

  QueueSessions(PostgreSQLContainer container) throws SQLException {
    database = MigratedPostgres.migrate(container);
    Instant now = Instant.parse("2026-03-02T12:00:00Z");
    admin = database.admin();
    TenantFixtures.createOrganization(admin, ORGANIZATION, "organization", now);
    TenantFixtures.createAccount(admin, ACCOUNT, ORGANIZATION, ENVIRONMENT, "account", now);
    TenantFixtures.createAccount(admin, SIBLING_ACCOUNT, ORGANIZATION, ENVIRONMENT, "sibling", now);
  }

  Connection worker() throws SQLException {
    return database.connectAs("app_worker");
  }

  HikariDataSource workerPool(int size) throws SQLException {
    return PhasedJobs.pool(
        database.container().getJdbcUrl(), "app_worker", database.passwordOf("app_worker"), size);
  }

  @Override
  public void close() throws SQLException {
    admin.close();
  }

  record Claim(UUID job, int attempt, UUID token) {}

  /** Job pendente, com tentativas e erro de execuções anteriores. */
  UUID enqueue(String type, int attempts, @Nullable String lastError) throws SQLException {
    UUID id = UUID.randomUUID();
    try (PreparedStatement statement =
        admin.prepareStatement(
            """
            INSERT INTO public.job
              (id, organization_id, account_id, environment, type, max_attempts, run_at,
               created_at, status, attempts, last_error)
            VALUES (?, ?, ?, ?, ?, 1000, clock_timestamp() - interval '1 minute',
                    clock_timestamp(), 'pending', ?, ?)
            """)) {
      statement.setObject(1, id);
      statement.setObject(2, ORGANIZATION);
      statement.setObject(3, ACCOUNT);
      statement.setString(4, ENVIRONMENT);
      statement.setString(5, type);
      statement.setInt(6, attempts);
      statement.setString(7, lastError);
      statement.executeUpdate();
    }
    return id;
  }

  /** Reivindica na transação corrente da conexão, ou em autocommit. */
  static List<Claim> claim(Connection worker, String type, int limit, String lease)
      throws SQLException {
    List<Claim> claims = new ArrayList<>();
    try (PreparedStatement statement =
        worker.prepareStatement(
            "SELECT job_id, attempt, lease_token FROM public.claim_jobs(?, ?, ?::interval)")) {
      statement.setString(1, type);
      statement.setInt(2, limit);
      statement.setString(3, lease);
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

  static Claim claimOne(Connection worker, String type) throws SQLException {
    List<Claim> claims = claim(worker, type, 1, "5 minutes");
    assertThat(claims).hasSize(1);
    return claims.getFirst();
  }

  static void openContext(Connection connection, String scope, @Nullable UUID account)
      throws SQLException {
    try (PreparedStatement statement =
        connection.prepareStatement("SELECT public.open_tenant_context(?, ?, ?, ?)")) {
      statement.setString(1, scope);
      statement.setString(2, ENVIRONMENT);
      statement.setObject(3, ORGANIZATION);
      statement.setObject(4, account);
      statement.executeQuery().close();
    }
  }

  /** Chama a função na transação corrente, sem abrir contexto. */
  static boolean call(Connection connection, String function, Object... arguments)
      throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement("SELECT public." + function)) {
      for (int index = 0; index < arguments.length; index++) {
        statement.setObject(index + 1, arguments[index]);
      }
      try (ResultSet result = statement.executeQuery()) {
        assertThat(result.next()).isTrue();
        return result.getBoolean(1);
      }
    }
  }

  /** Uma transação no escopo da conta do job, como o worker faz. */
  static boolean inAccount(Connection worker, String function, Object... arguments)
      throws SQLException {
    return inScope(worker, "account", ACCOUNT, function, arguments);
  }

  static boolean inScope(
      Connection worker, String scope, @Nullable UUID account, String function, Object... arguments)
      throws SQLException {
    worker.setAutoCommit(false);
    try {
      openContext(worker, scope, account);
      boolean changed = call(worker, function, arguments);
      worker.commit();
      return changed;
    } catch (SQLException | RuntimeException e) {
      worker.rollback();
      throw e;
    } finally {
      worker.setAutoCommit(true);
    }
  }

  static boolean release(Connection worker, UUID job, @Nullable UUID token) throws SQLException {
    return inAccount(worker, "release_job(?, ?::uuid)", job, token);
  }

  static boolean complete(Connection worker, Claim claim) throws SQLException {
    return inAccount(worker, "complete_job(?, ?, clock_timestamp())", claim.job(), claim.token());
  }

  /** A linha inteira, para comparar antes e depois. */
  String row(UUID job) throws SQLException {
    try (PreparedStatement statement =
        admin.prepareStatement("SELECT j::text FROM public.job j WHERE id = ?")) {
      statement.setObject(1, job);
      try (ResultSet result = statement.executeQuery()) {
        assertThat(result.next()).isTrue();
        return result.getString(1);
      }
    }
  }

  record State(String status, int attempts, @Nullable UUID token) {}

  State state(UUID job) throws SQLException {
    try (PreparedStatement statement =
        admin.prepareStatement(
            "SELECT status, attempts, lease_token FROM public.job WHERE id = ?")) {
      statement.setObject(1, job);
      try (ResultSet result = statement.executeQuery()) {
        assertThat(result.next()).isTrue();
        return new State(result.getString(1), result.getInt(2), result.getObject(3, UUID.class));
      }
    }
  }

  void update(String sql) throws SQLException {
    try (Statement statement = admin.createStatement()) {
      statement.executeUpdate(sql);
    }
  }

  void expireLease(UUID job) throws SQLException {
    update(
        "UPDATE public.job SET lease_until = clock_timestamp() - interval '1 second'"
            + " WHERE status = 'running' AND id = '"
            + job
            + "'");
  }

  static int backendPid(Connection connection) throws SQLException {
    try (Statement statement = connection.createStatement();
        ResultSet result = statement.executeQuery("SELECT pg_backend_pid()")) {
      result.next();
      return result.getInt(1);
    }
  }

  /** Espera a sessão ficar parada numa trava. */
  void awaitLockWait(int pid) throws SQLException, InterruptedException {
    long giveUp = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
    try (PreparedStatement statement =
        admin.prepareStatement(
            "SELECT wait_event_type = 'Lock' FROM pg_catalog.pg_stat_activity WHERE pid = ?")) {
      statement.setInt(1, pid);
      while (System.nanoTime() < giveUp) {
        try (ResultSet result = statement.executeQuery()) {
          if (result.next() && result.getBoolean(1)) {
            return;
          }
        }
        Thread.sleep(20);
      }
    }
    throw new AssertionError("the session did not wait for the lock");
  }
}
