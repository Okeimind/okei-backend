package io.github.okeimind.shared.adapters.tsa;

import static org.assertj.core.api.Assertions.assertThat;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.github.okeimind.db.MigratedPostgres;
import io.github.okeimind.db.TenantFixtures;
import io.github.okeimind.ops.EphemeralValue;
import io.github.okeimind.ops.Job;
import io.github.okeimind.ops.JobPayload;
import io.github.okeimind.ops.JobQueue;
import io.github.okeimind.ops.JobTenant;
import io.github.okeimind.ops.PermanentJobFailureException;
import io.github.okeimind.ops.PhasedJobHandler;
import io.github.okeimind.ops.internal.jobs.JdbcJobQueue;
import io.github.okeimind.ops.internal.jobs.JobProperties;
import io.github.okeimind.ops.internal.jobs.JobRunner;
import io.github.okeimind.ops.internal.jobs.JobStore;
import io.github.okeimind.privacy.KeystoreTestSupport;
import io.github.okeimind.shared.InvalidTimestampException;
import io.github.okeimind.shared.MutableClock;
import io.github.okeimind.shared.TimestampEnvironment;
import io.github.okeimind.shared.TimestampException;
import io.github.okeimind.shared.TimestampPort;
import io.github.okeimind.shared.TimestampResult;
import io.github.okeimind.shared.TimestampUnavailableException;
import io.github.okeimind.shared.UuidV7Generator;
import io.github.okeimind.tenancy.TenantContext;
import io.github.okeimind.tenancy.TenantScope;
import io.github.okeimind.tenancy.internal.JdbcTenantContext;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.Banner;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Retry do carimbo pela fila de jobs, no PostgreSQL com as migrações reais e a aplicação no perfil
 * {@code worker}. A porta não repete nada: com a TSA fora do ar o tratador devolve a falha
 * repetível e a fila reagenda o job com backoff; com a TSA de volta o job termina em {@code done}.
 * Um carimbo inválido leva o job a {@code failed} na primeira tentativa, com a classe do erro e sem
 * o texto da resposta.
 *
 * <p>O tratador roda em três fases e chama a porta na segunda, sem transação e sem conexão do pool:
 * o worker tem uma conexão só, e outra thread a usa enquanto a TSA não responde.
 */
@Testcontainers
class TimestampJobRetryIT {

  private static final String TYPE = "test.timestamp";
  private static final Duration BACKOFF_BASE = Duration.ofSeconds(10);
  private static final int MAX_ATTEMPTS = 5;
  private static final MutableClock CLOCK = new MutableClock(TsaTestPki.START, ZoneOffset.UTC);
  private static final JobTenant TENANT =
      new JobTenant(UUID.randomUUID(), UUID.randomUUID(), "production");
  private static final List<Object> OUTCOMES = new CopyOnWriteArrayList<>();

  @Container private static final PostgreSQLContainer POSTGRES = MigratedPostgres.newContainer();

  private static MigratedPostgres database;
  private static TsaTestPki fixtures;
  private static SpyTsa spy;
  private static ConfigurableApplicationContext worker;
  private static JobRunner runner;
  private static HikariDataSource apiDataSource;
  private static TenantContext apiTenants;
  private static JobQueue apiQueue;

  @BeforeAll
  static void start() throws SQLException {
    fixtures = TsaTestPki.get();
    spy = SpyTsa.http(SpyTsa.status(503, Map.of("Retry-After", "30"), new byte[0]));
    database = MigratedPostgres.migrate(POSTGRES);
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
    }
    worker =
        new SpringApplicationBuilder(WorkerApplication.class)
            .profiles("worker", "test")
            .initializers(KeystoreTestSupport.inMemoryKms())
            .properties(KeystoreTestSupport.UNUSED_KEYSTORE)
            .web(WebApplicationType.NONE)
            .bannerMode(Banner.Mode.OFF)
            .run(
                "--spring.autoconfigure.exclude=",
                "--spring.flyway.enabled=false",
                "--spring.datasource.url=" + POSTGRES.getJdbcUrl(),
                "--spring.datasource.username=app_worker",
                "--spring.datasource.password=" + database.passwordOf("app_worker"),
                "--spring.datasource.hikari.maximum-pool-size=1",
                "--okei.environment=test",
                "--okei.outbound.allow-loopback=true",
                "--okei.jobs.enabled=false",
                "--okei.jobs.backoff-base=" + BACKOFF_BASE,
                "--okei.jobs.backoff-max=1h",
                "--okei.jobs.backoff-jitter=0",
                "--okei.jobs.max-attempts=" + MAX_ATTEMPTS,
                "--okei.tsa.production.url=" + spy.uri(),
                "--okei.tsa.production.trust-anchors=" + fixtures.anchorOf(fixtures.production));
    runner = worker.getBean(JobRunner.class);

    HikariConfig config = new HikariConfig();
    config.setJdbcUrl(POSTGRES.getJdbcUrl());
    config.setUsername("app_api");
    config.setPassword(database.passwordOf("app_api"));
    config.setMaximumPoolSize(2);
    apiDataSource = new HikariDataSource(config);
    apiTenants =
        new JdbcTenantContext(apiDataSource, new DataSourceTransactionManager(apiDataSource));
    apiQueue =
        new JdbcJobQueue(
            new JobStore(apiDataSource), new UuidV7Generator(CLOCK), CLOCK, MAX_ATTEMPTS);
  }

  @AfterAll
  static void stop() {
    if (worker != null) {
      worker.close();
    }
    if (apiDataSource != null) {
      apiDataSource.close();
    }
    if (spy != null) {
      spy.close();
    }
  }

  @Test
  void unavailableTsaIsRetriedByTheQueueUntilItComesBack() throws SQLException {
    spy.behavior(SpyTsa.status(503, Map.of("Retry-After", "30"), new byte[0]));
    UUID id = enqueue();

    assertThat(runner.runOnce(TYPE)).isEqualTo(1);
    JobRow first = row(id);
    assertThat(first.status()).isEqualTo("pending");
    assertThat(first.attempts()).isEqualTo(1);
    assertThat(first.lastError()).isEqualTo(TimestampUnavailableException.class.getName());

    spy.behavior(SpyTsa.status(500, Map.of(), "erro interno".getBytes()));
    rewind(id, BACKOFF_BASE);
    assertThat(runner.runOnce(TYPE)).isEqualTo(1);
    assertThat(row(id).status()).isEqualTo("pending");
    assertThat(row(id).attempts()).isEqualTo(2);
    assertThat(runner.runOnce(TYPE)).as("antes do backoff").isZero();

    spy.behavior(TimestampAttackIT.valid(fixtures.production));
    rewind(id, BACKOFF_BASE.multipliedBy(2));
    assertThat(runner.runOnce(TYPE)).isEqualTo(1);

    JobRow done = row(id);
    assertThat(done.status()).isEqualTo("done");
    assertThat(done.attempts()).isEqualTo(3);
    assertThat(OUTCOMES)
        .anySatisfy(outcome -> assertThat(outcome).isInstanceOf(TimestampResult.class));
  }

  @Test
  void invalidTimestampIsNotRetriedAndTheJobFailsWithTheErrorClassOnly() throws SQLException {
    spy.behavior(
        SpyTsa.reply(request ->
            TokenMinter.granted(TsaTestPki.tsaOf(fixtures.other), request, CLOCK.instant())));
    UUID id = enqueue();

    assertThat(runner.runOnce(TYPE)).isEqualTo(1);

    JobRow failed = row(id);
    assertThat(failed.status()).isEqualTo("failed");
    assertThat(failed.attempts()).isEqualTo(1);
    assertThat(failed.lastError()).isEqualTo(InvalidTimestampException.class.getName());
    assertThat(failed.lastError()).doesNotContain("untrusted");

    rewind(id, Duration.ofDays(1));
    assertThat(runner.runOnce(TYPE)).isZero();
  }

  /** A espera pela TSA não segura a única conexão do worker nem deixa transação aberta. */
  @Test
  void anotherThreadUsesTheOnlyConnectionWhileTheTsaDoesNotAnswer() throws Exception {
    CountDownLatch asked = new CountDownLatch(1);
    CountDownLatch answer = new CountDownLatch(1);
    SpyTsa.Behavior valid = TimestampAttackIT.valid(fixtures.production);
    spy.behavior((exchange, request) -> {
      asked.countDown();
      answer.await(30, TimeUnit.SECONDS);
      valid.respond(exchange, request);
    });
    UUID id = enqueue();
    ExecutorService executor = Executors.newFixedThreadPool(2);
    try {
      Future<Integer> work = executor.submit(() -> runner.runOnce(TYPE));
      assertThat(asked.await(30, TimeUnit.SECONDS)).isTrue();

      DataSource pool = worker.getBean(DataSource.class);
      Future<Boolean> borrowed =
          executor.submit(() -> {
            try (Connection connection = pool.getConnection()) {
              return connection.isValid(1);
            }
          });
      // Abaixo do prazo de resposta da TSA (10 s): a conexão não pode ter vindo do fim da chamada.
      assertThat(borrowed.get(5, TimeUnit.SECONDS)).isTrue();
      assertThat(openWorkerTransactions()).isZero();
      assertThat(work.isDone()).isFalse();

      answer.countDown();
      assertThat(work.get(30, TimeUnit.SECONDS)).isEqualTo(1);
    } finally {
      answer.countDown();
      executor.shutdownNow();
    }
    assertThat(row(id).status()).isEqualTo("done");
  }

  @Test
  void leaseIsLongerThanTheTsaDeadlinesPlusTheLastPhase() {
    TsaProperties tsa = worker.getBean(TsaProperties.class);
    PhasedJobHandler<?, ?> handler = worker.getBean(PhasedJobHandler.class);

    assertThat(handler.callDeadline()).isEqualTo(tsa.connectTimeout().plus(tsa.readTimeout()));
    assertThat(worker.getBean(JobProperties.class).lease())
        .isGreaterThan(handler.callDeadline().plus(handler.applyDeadline()));
  }

  // Apoio

  private static int openWorkerTransactions() throws SQLException {
    try (Connection admin = database.admin();
        PreparedStatement statement =
            admin.prepareStatement(
                "SELECT count(*) FROM pg_catalog.pg_stat_activity"
                    + " WHERE usename = 'app_worker' AND xact_start IS NOT NULL");
        ResultSet result = statement.executeQuery()) {
      result.next();
      return result.getInt(1);
    }
  }

  private static UUID enqueue() {
    return apiTenants.call(
        TenantScope.account(TENANT.environment(), TENANT.organizationId(), TENANT.accountId()),
        status ->
            apiQueue.enqueue(TENANT, TYPE, JobPayload.of(Map.of("accountId", TENANT.accountId()))));
  }

  private record JobRow(String status, int attempts, String lastError) {}

  private static JobRow row(UUID id) throws SQLException {
    try (Connection admin = database.admin();
        PreparedStatement statement =
            admin.prepareStatement(
                "SELECT status, attempts, last_error FROM public.job WHERE id = ?")) {
      statement.setObject(1, id);
      try (ResultSet result = statement.executeQuery()) {
        assertThat(result.next()).isTrue();
        return new JobRow(result.getString(1), result.getInt(2), result.getString(3));
      }
    }
  }

  /** Simula a passagem do tempo para o banco, como no teste da fila. */
  private static void rewind(UUID id, Duration elapsed) throws SQLException {
    try (Connection admin = database.admin();
        PreparedStatement statement =
            admin.prepareStatement(
                "UPDATE public.job SET run_at = run_at - make_interval(secs => ?),"
                    + " lease_until = lease_until - make_interval(secs => ?) WHERE id = ?")) {
      statement.setDouble(1, elapsed.toMillis() / 1000.0);
      statement.setDouble(2, elapsed.toMillis() / 1000.0);
      statement.setObject(3, id);
      assertThat(statement.executeUpdate()).isEqualTo(1);
    }
  }

  /** Worker com o relógio do teste e o tratador que pede o carimbo. */
  @EnableAutoConfiguration
  static class WorkerApplication {

    @Bean
    Clock clock() {
      return CLOCK;
    }

    @Bean
    UuidV7Generator uuidV7Generator(Clock clock) {
      return new UuidV7Generator(clock);
    }

    @Bean
    PhasedJobHandler<byte[], TimestampResult> timestampHandler(
        TimestampPort port, TsaProperties tsa) {
      return new TimestampHandler(port, tsa);
    }
  }

  /** O resumo sai da primeira fase, o carimbo é pedido na segunda e o resultado sai na terceira. */
  private static final class TimestampHandler implements PhasedJobHandler<byte[], TimestampResult> {

    private final TimestampPort port;
    private final TsaProperties tsa;

    TimestampHandler(TimestampPort port, TsaProperties tsa) {
      this.port = port;
      this.tsa = tsa;
    }

    @Override
    public String type() {
      return TYPE;
    }

    @Override
    public EphemeralValue<byte[]> prepare(Job job) {
      return EphemeralValue.of(TimestampAttackIT.digest("job " + job.id()));
    }

    @Override
    public TimestampResult call(Job job, EphemeralValue<byte[]> digest) {
      try {
        return port.timestamp(TimestampEnvironment.PRODUCTION, "SHA-256", digest.get());
      } catch (TimestampException e) {
        OUTCOMES.add(e);
        if (!e.retryable()) {
          throw new PermanentJobFailureException(e);
        }
        throw e;
      }
    }

    @Override
    public void apply(Job job, EphemeralValue<byte[]> digest, TimestampResult result) {
      OUTCOMES.add(result);
    }

    @Override
    public Duration callDeadline() {
      return tsa.connectTimeout().plus(tsa.readTimeout());
    }

    @Override
    public Duration applyDeadline() {
      return Duration.ofSeconds(5);
    }
  }
}
