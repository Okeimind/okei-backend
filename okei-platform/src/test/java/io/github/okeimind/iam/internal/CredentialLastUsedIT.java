package io.github.okeimind.iam.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.github.okeimind.db.CredentialFixtures;
import io.github.okeimind.db.CredentialFixtures.Credential;
import io.github.okeimind.db.CredentialFixtures.Spec;
import io.github.okeimind.db.MigratedPostgres;
import io.github.okeimind.db.TenantFixtures;
import io.github.okeimind.iam.RequestActor;
import io.github.okeimind.iam.TestActors;
import io.github.okeimind.tenancy.TenantScope;
import io.github.okeimind.tenancy.internal.JdbcTenantContext;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * A gravação do último uso no PostgreSQL, conectada como {@code app_api}: a precisão, o maior
 * instante, o escopo da credencial e a linha presa por outra transação. Cada acumulador faz o papel
 * de uma instância da aplicação.
 */
@Testcontainers
class CredentialLastUsedIT {

  private static final String PRODUCTION = "production";
  private static final Instant CREATED = Instant.parse("2026-03-02T12:00:00Z");
  private static final Instant USED = Instant.parse("2026-05-04T10:00:00Z");

  /** Trava de teste, não critério de desempenho. */
  private static final Duration LIMIT = Duration.ofSeconds(120);

  /**
   * Entre o prazo de 1 s da gravação e os 10 s que o papel tem no servidor: acima dele, quem cortou
   * a espera foi o servidor.
   */
  private static final Duration BEFORE_THE_SERVER = Duration.ofSeconds(5);

  private static final int THREADS = 64;
  private static final int CREDENTIALS = 8;
  private static final int PER_THREAD = 8_192;
  private static final int ROUNDS = 3;

  private static final UUID ORG = UUID.randomUUID();
  private static final UUID ACCOUNT = UUID.randomUUID();
  private static final UUID SIBLING = UUID.randomUUID();
  private static final TenantScope ORG_SCOPE = TenantScope.org(PRODUCTION, ORG);
  private static final TenantScope ACCOUNT_SCOPE = TenantScope.account(PRODUCTION, ORG, ACCOUNT);

  @Container private static final PostgreSQLContainer POSTGRES = MigratedPostgres.newContainer();

  private static MigratedPostgres database;
  private static HikariDataSource pool;
  private static TenantLastUsedWriter writer;

  private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
  private Credential ofAccount;
  private Credential ofOrganization;

  @BeforeAll
  static void start() throws SQLException {
    database = MigratedPostgres.migrate(POSTGRES);
    try (Connection admin = database.admin()) {
      TenantFixtures.createOrganization(admin, ORG, "organization", CREATED);
      TenantFixtures.createAccount(admin, ACCOUNT, ORG, PRODUCTION, "account", CREATED);
      TenantFixtures.createAccount(admin, SIBLING, ORG, PRODUCTION, "sibling", CREATED);
    }
    HikariConfig config = new HikariConfig();
    config.setJdbcUrl(POSTGRES.getJdbcUrl());
    config.setUsername("app_api");
    config.setPassword(database.passwordOf("app_api"));
    config.setMaximumPoolSize(4);
    pool = new HikariDataSource(config);
    writer =
        new TenantLastUsedWriter(
            new JdbcTenantContext(pool, new DataSourceTransactionManager(pool)),
            new LastUsedRepository(pool));
  }

  @AfterAll
  static void stop() {
    if (pool != null) {
      pool.close();
    }
  }

  @BeforeEach
  void createCredentials() throws SQLException {
    ofAccount = credential(ACCOUNT);
    ofOrganization = credential(null);
  }

  // Precisão e o maior instante

  /** O driver arredondaria o nanossegundo para cima, para depois do uso. */
  @ParameterizedTest
  @CsvSource({
    "2026-05-04T10:00:00Z,           2026-05-04T10:00:00Z",
    "2026-05-04T10:00:00.500Z,       2026-05-04T10:00:00.500Z",
    "2026-05-04T10:00:00.123456Z,    2026-05-04T10:00:00.123456Z",
    "2026-05-04T10:00:00.123456999Z, 2026-05-04T10:00:00.123456Z"
  })
  void theRowKeepsTheTruncatedInstantAndNeverGoesBack(Instant used, Instant stored)
      throws SQLException {
    LastUsedAccumulator instance = instance();
    assertThat(lastUsed(ofAccount)).isNull();

    instance.authenticated(actor(ofAccount), used);
    assertThat(lastUsed(ofAccount)).as("antes da gravação").isNull();
    instance.flush();
    assertThat(lastUsed(ofAccount)).isEqualTo(stored);

    instance.authenticated(actor(ofAccount), stored.minusNanos(1_000));
    instance.flush();
    assertThat(lastUsed(ofAccount)).as("um microssegundo antes").isEqualTo(stored);

    instance.authenticated(actor(ofAccount), stored.plusNanos(1_000));
    instance.flush();
    assertThat(lastUsed(ofAccount))
        .as("um microssegundo depois")
        .isEqualTo(stored.plusNanos(1_000));
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void ofTwoInstancesTheGreatestInstantStaysInAnyOrder(boolean laterFirst) throws SQLException {
    LastUsedAccumulator early = instance();
    LastUsedAccumulator late = instance();
    early.authenticated(actor(ofAccount), USED);
    late.authenticated(actor(ofAccount), USED.plusSeconds(7));

    (laterFirst ? late : early).flush();
    (laterFirst ? early : late).flush();

    assertThat(lastUsed(ofAccount)).isEqualTo(USED.plusSeconds(7));
  }

  /** A instância que cai leva só o que anotou depois da última gravação. */
  @Test
  void aCrashKeepsThePreviousValue() throws SQLException {
    LastUsedAccumulator crashed = instance();
    crashed.authenticated(actor(ofAccount), USED);
    crashed.flush();
    crashed.authenticated(actor(ofAccount), USED.plusSeconds(200));

    instance().flush();

    assertThat(lastUsed(ofAccount)).isEqualTo(USED);
  }

  // Escopo

  @Test
  void theOrganizationCredentialActingForAnAccountIsWrittenInItsOwnScope() throws SQLException {
    LastUsedAccumulator instance = instance();
    instance.authenticated(
        TestActors.of(ofOrganization.id(), ACCOUNT_SCOPE, ACCOUNT, Set.of("envelopes:read")), USED);

    instance.flush();

    assertThat(lastUsed(ofOrganization)).isEqualTo(USED);
    assertThat(writes("written")).isEqualTo(1);
  }

  @Test
  void aScopeThatDoesNotSeeTheCredentialWritesNothing() throws SQLException {
    TenantScope sibling = TenantScope.account(PRODUCTION, ORG, SIBLING);

    assertThat(writer.write(sibling, ofAccount.id(), USED)).isFalse();
    assertThat(writer.write(ACCOUNT_SCOPE, ofOrganization.id(), USED)).isFalse();
    assertThat(writer.write(TenantScope.org("sandbox", ORG), ofOrganization.id(), USED)).isFalse();

    assertThat(lastUsed(ofAccount)).isNull();
    assertThat(lastUsed(ofOrganization)).isNull();
    assertThat(writer.write(ACCOUNT_SCOPE, ofAccount.id(), USED)).as("controle").isTrue();
  }

  // Linha presa

  /** A rotação segura a linha antiga com {@code FOR SHARE}, e a revogação, com o UPDATE. */
  @ParameterizedTest
  @ValueSource(strings = {"FOR SHARE", "FOR NO KEY UPDATE"})
  void aLockedRowFailsAtOnceAndTheUseWaitsForTheNextRound(String lock) throws Exception {
    LastUsedAccumulator instance = instance();
    instance.authenticated(actor(ofAccount), USED);
    instance.authenticated(actor(ofOrganization), USED);
    try (Connection business = database.admin();
        Statement statement = business.createStatement()) {
      business.setAutoCommit(false);
      statement.execute(
          "SELECT id FROM public.api_credential WHERE id = '" + ofAccount.id() + "' " + lock);

      Throwable refused = catchThrowable(() -> writer.write(ACCOUNT_SCOPE, ofAccount.id(), USED));
      assertThat(sqlState(refused)).isEqualTo("55P03");
      assertThat(refused).hasMessageNotContaining(ofAccount.keyId());

      instance.flush();
      assertThat(lastUsed(ofOrganization)).as("a outra credencial da rodada").isEqualTo(USED);
      assertThat(lastUsed(ofAccount)).isNull();
      assertThat(writes("postponed")).isEqualTo(1);
      business.rollback();
    }

    instance.flush();

    assertThat(lastUsed(ofAccount)).isEqualTo(USED);
    assertThat(writes("written")).isEqualTo(2);
  }

  /**
   * A trava da tabela, como a de uma migração, não passa pelo {@code NOWAIT}. Quem corta a espera é
   * o teto da gravação, antes do prazo do servidor, que também a adiaria.
   */
  @Test
  void aLockedTablePostponesTheWrite() throws Exception {
    LastUsedAccumulator instance = instance();
    instance.authenticated(actor(ofAccount), USED);
    ExecutorService thread = Executors.newSingleThreadExecutor();
    try (Connection migration = database.admin();
        Statement statement = migration.createStatement()) {
      migration.setAutoCommit(false);
      statement.execute("LOCK TABLE public.api_credential IN ACCESS EXCLUSIVE MODE");

      long start = System.nanoTime();
      thread.submit(instance::flush).get(LIMIT.toSeconds(), TimeUnit.SECONDS);
      Duration waited = Duration.ofNanos(System.nanoTime() - start);

      assertThat(writes("postponed")).isEqualTo(1);
      assertThat(waited).isLessThan(BEFORE_THE_SERVER);
      migration.rollback();
    } finally {
      thread.shutdownNow();
    }

    instance.flush();
    assertThat(lastUsed(ofAccount)).isEqualTo(USED);
  }

  // Volume

  /**
   * 524.288 anotações por rodada, de 64 threads sobre 8 credenciais, divididas entre duas
   * instâncias que gravam no banco enquanto as anotações chegam. O máximo esperado é calculado
   * antes, sem concorrência.
   */
  @Test
  void twoInstancesUnderLoadLeaveTheGreatestInstantInEveryRow() throws Exception {
    for (int round = 0; round < ROUNDS; round++) {
      List<Credential> credentials = new ArrayList<>();
      for (int i = 0; i < CREDENTIALS; i++) {
        credentials.add(credential(i % 2 == 0 ? ACCOUNT : null));
      }
      int[][] offsets = offsets(round);
      Map<UUID, Instant> expected = new HashMap<>();
      for (int[] ofThread : offsets) {
        for (int i = 0; i < PER_THREAD; i++) {
          expected.merge(
              credentials.get(i % CREDENTIALS).id(),
              USED.plusNanos(ofThread[i] * 1_000L),
              (a, b) -> a.isBefore(b) ? b : a);
        }
      }

      race(credentials, offsets);

      Map<UUID, Instant> stored = new HashMap<>();
      for (Credential credential : credentials) {
        stored.put(credential.id(), lastUsed(credential));
      }
      assertThat(stored).as("rodada %d", round).isEqualTo(expected);
    }
  }

  private void race(List<Credential> credentials, int[][] offsets) throws Exception {
    List<LastUsedAccumulator> instances = List.of(instance(), instance());
    AtomicBoolean done = new AtomicBoolean();
    CountDownLatch start = new CountDownLatch(1);
    ExecutorService threads = Executors.newFixedThreadPool(THREADS + instances.size());
    try {
      List<Future<?>> flushers = new ArrayList<>();
      for (LastUsedAccumulator instance : instances) {
        flushers.add(
            threads.submit(() -> {
              while (!done.get()) {
                instance.flush();
              }
            }));
      }
      List<Future<?>> requests = new ArrayList<>();
      for (int t = 0; t < THREADS; t++) {
        int[] ofThread = offsets[t];
        LastUsedAccumulator instance = instances.get(t % instances.size());
        requests.add(
            threads.submit(() -> {
              start.await();
              for (int i = 0; i < PER_THREAD; i++) {
                instance.authenticated(
                    actor(credentials.get(i % CREDENTIALS)), USED.plusNanos(ofThread[i] * 1_000L));
              }
              return null;
            }));
      }
      start.countDown();
      for (Future<?> request : requests) {
        request.get(LIMIT.toSeconds(), TimeUnit.SECONDS);
      }
      done.set(true);
      for (Future<?> flusher : flushers) {
        flusher.get(LIMIT.toSeconds(), TimeUnit.SECONDS);
      }
    } finally {
      done.set(true);
      threads.shutdownNow();
      assertThat(threads.awaitTermination(LIMIT.toSeconds(), TimeUnit.SECONDS)).isTrue();
    }
    // Sem disputa, uma rodada de cada instância grava o que sobrou.
    instances.forEach(LastUsedAccumulator::flush);
  }

  private static int[][] offsets(int round) {
    Random random = new Random(7_300 + round);
    int[][] offsets = new int[THREADS][PER_THREAD];
    for (int[] ofThread : offsets) {
      for (int i = 0; i < PER_THREAD; i++) {
        ofThread[i] = random.nextInt(1_000_000_000);
      }
    }
    return offsets;
  }

  // Apoio

  private LastUsedAccumulator instance() {
    return new LastUsedAccumulator(writer, registry);
  }

  private double writes(String result) {
    return registry.get(LastUsedAccumulator.WRITES).tag("result", result).counter().count();
  }

  private static RequestActor actor(Credential credential) {
    return TestActors.of(
        credential.id(),
        credential.accountId() == null ? ORG_SCOPE : ACCOUNT_SCOPE,
        null,
        Set.of("envelopes:read"));
  }

  private static Credential credential(@Nullable UUID account) throws SQLException {
    try (Connection admin = database.admin()) {
      return CredentialFixtures.create(admin, Spec.of(ORG, account, PRODUCTION, CREATED));
    }
  }

  private static @Nullable Instant lastUsed(Credential credential) throws SQLException {
    try (Connection admin = database.admin();
        PreparedStatement statement =
            admin.prepareStatement("SELECT last_used_at FROM public.api_credential WHERE id = ?")) {
      statement.setObject(1, credential.id());
      try (ResultSet row = statement.executeQuery()) {
        assertThat(row.next()).isTrue();
        OffsetDateTime value = row.getObject(1, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
      }
    }
  }

  private static @Nullable String sqlState(@Nullable Throwable failure) {
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      if (cause instanceof SQLException sql) {
        return sql.getSQLState();
      }
    }
    return null;
  }
}
