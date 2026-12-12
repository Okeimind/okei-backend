package io.github.okeimind.privacy;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.db.KeystorePostgres;
import io.github.okeimind.privacy.internal.keys.JdbcSignerKeyRepository;
import io.github.okeimind.privacy.internal.keys.KeystoreRewrite;
import io.github.okeimind.privacy.internal.keys.KeystoreRewrite.Outcome;
import io.github.okeimind.shared.MutableClock;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.postgresql.ds.PGSimpleDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Reescrita diária da {@code signer_key} pelo papel {@code ks_maintainer}, com o método do gate: a
 * chave destruída é a última tupla da página; um {@code VACUUM} comum; a busca dos 60 bytes da
 * {@code wrapped_key} nos arquivos da tabela; a reescrita; a busca de novo. Os resultados que não
 * são critério (a primeira busca e o tamanho por chave) vão para {@code
 * target/keystore-rewrite.txt}.
 */
@Testcontainers
class KeystoreRewriteIT {

  @Container private static final PostgreSQLContainer KEYSTORE = KeystorePostgres.newContainer();

  @TempDir static Path directory;

  private static KeystorePostgres keystore;
  private static DataSource app;
  private static DataSource maintainer;
  private static KmsPort kms;

  private static final Path REPORT = Path.of("target", "keystore-rewrite.txt");
  private static final Duration LOCK_TIMEOUT = Duration.ofMillis(500);

  private static final MutableClock CLOCK =
      new MutableClock(Instant.parse("2026-12-13T03:00:00Z"), ZoneOffset.UTC);

  @BeforeAll
  static void start() throws Exception {
    keystore = KeystorePostgres.migrate(KEYSTORE);
    app = dataSource("ks_app");
    maintainer = dataSource("ks_maintainer");
    kms = TestMasterKeys.write(directory.resolve("kms")).kms();
    Files.createDirectories(REPORT.getParent());
    Files.writeString(REPORT, "");
  }

  private static DataSource dataSource(String role) throws SQLException {
    PGSimpleDataSource dataSource = new PGSimpleDataSource();
    dataSource.setUrl(keystore.jdbcUrl());
    dataSource.setUser(role);
    dataSource.setPassword(keystore.passwordOf(role));
    return dataSource;
  }

  private static KeystoreRewrite rewrite(SimpleMeterRegistry registry) {
    return new KeystoreRewrite(maintainer, CLOCK, registry, LOCK_TIMEOUT);
  }

  private static void record(String line) throws Exception {
    Files.writeString(REPORT, line + "\n", StandardOpenOption.APPEND);
  }

  // Método do gate

  @Test
  void destroyedKeyThatWasTheLastTupleOfThePageLeavesTheTableFilesAfterTheRewrite()
      throws Exception {
    KeyService keys = new KeyService(new JdbcSignerKeyRepository(app), kms, CLOCK);
    UUID account = UUID.randomUUID();
    for (int i = 0; i < 40; i++) {
      keys.create(account, KeyEnvironment.PRODUCTION);
    }
    UUID last = lastTupleOfItsPage();
    byte[] wrapped = wrappedKey(last);
    long relfilenode = relfilenode();

    destroy(last);
    admin("VACUUM public.signer_key");
    admin("CHECKPOINT");
    boolean afterPlainVacuum = contains(tableFile(), wrapped);
    record(
        "busca dos 60 bytes depois do VACUUM comum (última tupla da página): "
            + (afterPlainVacuum ? "achados" : "não achados"));

    assertThat(rewrite(new SimpleMeterRegistry()).rewriteNow()).isEqualTo(Outcome.REWRITTEN);
    admin("CHECKPOINT");

    assertThat(relfilenode()).as("arquivo novo, conferido no catálogo").isNotEqualTo(relfilenode);
    assertThat(contains(tableFile(), wrapped)).as("depois da reescrita").isFalse();
    assertThat(contains(fileOf(relfilenode), wrapped)).as("arquivo antigo").isFalse();
    assertThat(keys.subkeys(otherKey(last))).isNotNull();
  }

  /**
   * Ataque pelas estatísticas do planejador: o {@code ANALYZE} (manual ou do autovacuum) guardaria
   * amostras da {@code wrapped_key} em {@code pg_statistic}, que a reescrita não apaga, e o {@code
   * ks_app} as leria por {@code pg_stats}. Depois da destruição, de um {@code ANALYZE}, da
   * reescrita e de um {@code CHECKPOINT}, o {@code ks_app} não acha nada, e os arquivos de {@code
   * pg_statistic} e do TOAST dela não têm os 60 bytes.
   */
  @Test
  void destroyedKeyDoesNotSurviveInThePlannerStatisticsAfterAnalyzeAndTheRewrite()
      throws Exception {
    KeyService keys = new KeyService(new JdbcSignerKeyRepository(app), kms, CLOCK);
    UUID account = UUID.randomUUID();
    for (int i = 0; i < 30; i++) {
      keys.create(account, KeyEnvironment.PRODUCTION);
    }
    UUID destroyed = keys.create(account, KeyEnvironment.PRODUCTION);
    byte[] wrapped = wrappedKey(destroyed);
    admin("ANALYZE public.signer_key");
    admin("ANALYZE public.kek");

    destroy(destroyed);
    assertThat(rewrite(new SimpleMeterRegistry()).rewriteNow()).isEqualTo(Outcome.REWRITTEN);
    admin("CHECKPOINT");

    try (Connection reader = app.getConnection();
        Statement statement = reader.createStatement();
        ResultSet result =
            statement.executeQuery(
                "SELECT count(*) FROM pg_stats WHERE schemaname = 'public'"
                    + " AND (tablename, attname) IN (('signer_key', 'wrapped_key'),"
                    + " ('kek', 'wrapped_data_key'))")) {
      result.next();
      assertThat(result.getInt(1)).as("estatísticas de coluna secreta lidas pelo ks_app").isZero();
    }
    assertThat(
            contains(file(path("SELECT pg_relation_filepath('pg_catalog.pg_statistic')")), wrapped))
        .as("pg_statistic")
        .isFalse();
    assertThat(
            contains(
                file(
                    path(
                        "SELECT pg_relation_filepath(reltoastrelid) FROM pg_class"
                            + " WHERE oid = 'pg_catalog.pg_statistic'::regclass")),
                wrapped))
        .as("TOAST de pg_statistic")
        .isFalse();
    assertThat(contains(tableFile(), wrapped)).as("arquivo da signer_key").isFalse();
  }

  @Test
  void rewriteFailsWithTheAlertWhenASecretColumnHasPlannerStatistics() throws Exception {
    KeyService keys = new KeyService(new JdbcSignerKeyRepository(app), kms, CLOCK);
    for (int i = 0; i < 5; i++) {
      keys.create(UUID.randomUUID(), KeyEnvironment.SANDBOX);
    }
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    KeystoreRewrite rewrite = rewrite(registry);
    try {
      admin("ALTER TABLE public.signer_key ALTER COLUMN wrapped_key SET STATISTICS 100");
      admin("ANALYZE public.signer_key");

      assertThat(rewrite.rewriteNow()).isEqualTo(Outcome.SECRET_STATISTICS);
      assertThat(registry.get(KeystoreRewrite.STATISTICS_METRIC).counter().count()).isEqualTo(1);
      assertThat(registry.get(KeystoreRewrite.FAILURES_METRIC).counter().count()).isEqualTo(1);
    } finally {
      admin("ALTER TABLE public.signer_key ALTER COLUMN wrapped_key SET STATISTICS 0");
      admin("SELECT pg_clear_attribute_stats('public', 'signer_key', 'wrapped_key', false)");
    }
    assertThat(rewrite.rewriteNow()).isEqualTo(Outcome.REWRITTEN);
  }

  @Test
  void openTransactionThatSeesTheDeadTupleMakesTheRewriteCopyItUntilItEnds() throws Exception {
    KeyService keys = new KeyService(new JdbcSignerKeyRepository(app), kms, CLOCK);
    UUID keyRef = keys.create(UUID.randomUUID(), KeyEnvironment.SANDBOX);
    byte[] wrapped = wrappedKey(keyRef);

    try (Connection reader = app.getConnection()) {
      reader.setAutoCommit(false);
      reader.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
      // O snapshot vale para o banco inteiro; ler outra tabela não segura trava na signer_key
      try (Statement statement = reader.createStatement();
          ResultSet result = statement.executeQuery("SELECT count(*) FROM kek")) {
        result.next();
      }
      destroy(keyRef);

      SimpleMeterRegistry registry = new SimpleMeterRegistry();
      assertThat(rewrite(registry).rewriteNow())
          .as("a rodada que copiou tupla morta não conta como sucesso")
          .isEqualTo(Outcome.DEAD_ROWS_KEPT);
      assertThat(registry.get(KeystoreRewrite.DEAD_ROWS_METRIC).counter().count()).isPositive();
      admin("CHECKPOINT");
      assertThat(contains(tableFile(), wrapped))
          .as("a transação aberta ainda enxerga a tupla")
          .isTrue();
      reader.commit();
    }

    assertThat(rewrite(new SimpleMeterRegistry()).rewriteNow()).isEqualTo(Outcome.REWRITTEN);
    admin("CHECKPOINT");
    assertThat(contains(tableFile(), wrapped)).isFalse();
  }

  @Test
  void sessionHoldingALockMakesTheRewriteFailByLockTimeoutWithoutHoldingKsAppWrites()
      throws Exception {
    KeyService keys = new KeyService(new JdbcSignerKeyRepository(app), kms, CLOCK);
    keys.create(UUID.randomUUID(), KeyEnvironment.PRODUCTION);
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    KeystoreRewrite rewrite = rewrite(registry);

    try (Connection holder = app.getConnection()) {
      holder.setAutoCommit(false);
      try (Statement statement = holder.createStatement()) {
        statement.executeQuery("SELECT 1 FROM signer_key LIMIT 1").close();
      }
      CompletableFuture<Outcome> attempt = CompletableFuture.supplyAsync(rewrite::rewriteNow);
      waitForLockWait();
      long started = System.nanoTime();
      UUID written = keys.create(UUID.randomUUID(), KeyEnvironment.PRODUCTION);
      long waited = System.nanoTime() - started;

      assertThat(attempt.get(30, TimeUnit.SECONDS)).isEqualTo(Outcome.LOCK_TIMEOUT);
      assertThat(keys.subkeys(written)).isNotNull();
      record(
          "escrita do ks_app enquanto a reescrita esperava a trava: "
              + TimeUnit.NANOSECONDS.toMillis(waited)
              + " ms (lock_timeout "
              + LOCK_TIMEOUT.toMillis()
              + " ms)");
      assertThat(Duration.ofNanos(waited)).isLessThan(LOCK_TIMEOUT.multipliedBy(10));
      holder.commit();
    }
    assertThat(rewrite.rewriteNow()).isEqualTo(Outcome.REWRITTEN);
    assertThat(registry.get(KeystoreRewrite.FAILURES_METRIC).counter().count()).isEqualTo(1);
    assertThat(registry.get(KeystoreRewrite.DURATION_METRIC).timer().count()).isEqualTo(1);
  }

  @Test
  void hourlyRoundsRewriteOnceADayRetryAfterAFailureAndAlertAfter24HoursAcrossRestarts()
      throws Exception {
    admin("DELETE FROM public.maintenance_run");
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    KeystoreRewrite rewrite = rewrite(registry);
    assertThat(rewrite.run()).isEqualTo(Outcome.REWRITTEN);
    long success = CLOCK.instant().getEpochSecond();
    assertThat(registry.get(KeystoreRewrite.LAST_SUCCESS_METRIC).gauge().value())
        .isEqualTo(success);

    CLOCK.advance(Duration.ofHours(1));
    assertThat(rewrite.run()).as("uma por dia").isEqualTo(Outcome.SKIPPED);
    CLOCK.advance(Duration.ofHours(21).plusMinutes(59));
    assertThat(rewrite.run()).isEqualTo(Outcome.SKIPPED);

    try (Connection holder = app.getConnection()) {
      holder.setAutoCommit(false);
      try (Statement statement = holder.createStatement()) {
        statement.executeQuery("SELECT 1 FROM signer_key LIMIT 1").close();
      }
      CLOCK.advance(Duration.ofMinutes(1));
      assertThat(rewrite.run()).isEqualTo(Outcome.LOCK_TIMEOUT);
      assertThat(registry.get(KeystoreRewrite.OVERDUE_METRIC).counter().count()).isZero();

      CLOCK.advance(Duration.ofHours(1));
      SimpleMeterRegistry restartedRegistry = new SimpleMeterRegistry();
      KeystoreRewrite restarted = rewrite(restartedRegistry);
      assertThat(restarted.run()).isEqualTo(Outcome.LOCK_TIMEOUT);
      assertThat(restartedRegistry.get(KeystoreRewrite.OVERDUE_METRIC).counter().count())
          .as("o alerta conta da última reescrita gravada, não da subida")
          .isEqualTo(1);
      assertThat(restartedRegistry.get(KeystoreRewrite.LAST_SUCCESS_METRIC).gauge().value())
          .isEqualTo(success);
      holder.commit();
    }
    CLOCK.advance(Duration.ofHours(1));
    assertThat(rewrite.run()).as("nova tentativa no mesmo dia").isEqualTo(Outcome.REWRITTEN);
    assertThat(rewrite.run()).isEqualTo(Outcome.SKIPPED);
  }

  @Test
  void sizePerKeyIsMeasuredWithTenThousandKeys() throws Exception {
    String database = "okei_keystore_size";
    keystore.executeAsAdmin("CREATE DATABASE " + database);
    String url = keystore.jdbcUrl().replace("/" + KeystorePostgres.DATABASE, "/" + database);
    org.flywaydb.core.Flyway.configure()
        .dataSource(url, KEYSTORE.getUsername(), KEYSTORE.getPassword())
        .locations("classpath:db/keystore")
        .load()
        .migrate();
    try (Connection admin =
            java.sql.DriverManager.getConnection(
                url, KEYSTORE.getUsername(), KEYSTORE.getPassword());
        Statement statement = admin.createStatement()) {
      statement.execute("INSERT INTO kek VALUES (1, decode(repeat('00', 60), 'hex'), now(), NULL)");
      statement.execute(
          "INSERT INTO signer_key SELECT gen_random_uuid(), gen_random_uuid(), 'production',"
              + " decode(md5(random()::text) || md5(random()::text) || md5(random()::text)"
              + " || substr(md5(random()::text), 1, 24), 'hex'), 1, now()"
              + " FROM generate_series(1, 10000)");
      statement.execute("VACUUM ANALYZE signer_key");
      try (ResultSet result =
          statement.executeQuery("SELECT pg_total_relation_size('signer_key') / 10000.0")) {
        result.next();
        double perKey = result.getDouble(1);
        record(
            "tamanho por chave com o índice, 10 mil chaves: "
                + String.format(java.util.Locale.ROOT, "%.1f", perKey)
                + " bytes");
        assertThat(perKey).isPositive();
      }
    }
  }

  // Apoio

  private static void destroy(UUID keyRef) {
    new JdbcSignerKeyRepository(app)
        .destroy(new Tombstone(keyRef, CLOCK.instant(), DestructionReason.RETENTION), () -> {});
  }

  /** A tupla de maior posição no último bloco da tabela. */
  private static UUID lastTupleOfItsPage() throws SQLException {
    try (Connection admin = keystore.admin();
        Statement statement = admin.createStatement();
        ResultSet result =
            statement.executeQuery(
                "SELECT key_ref FROM signer_key ORDER BY (ctid::text::point)[0] DESC,"
                    + " (ctid::text::point)[1] DESC LIMIT 1")) {
      result.next();
      return result.getObject(1, UUID.class);
    }
  }

  private static UUID otherKey(UUID except) throws SQLException {
    try (Connection admin = keystore.admin();
        PreparedStatement statement =
            admin.prepareStatement("SELECT key_ref FROM signer_key WHERE key_ref <> ? LIMIT 1")) {
      statement.setObject(1, except);
      try (ResultSet result = statement.executeQuery()) {
        result.next();
        return result.getObject(1, UUID.class);
      }
    }
  }

  private static byte[] wrappedKey(UUID keyRef) throws SQLException {
    try (Connection admin = keystore.admin();
        PreparedStatement statement =
            admin.prepareStatement("SELECT wrapped_key FROM signer_key WHERE key_ref = ?")) {
      statement.setObject(1, keyRef);
      try (ResultSet result = statement.executeQuery()) {
        assertThat(result.next()).isTrue();
        return result.getBytes(1);
      }
    }
  }

  private static long relfilenode() throws SQLException {
    try (Connection admin = keystore.admin();
        Statement statement = admin.createStatement();
        ResultSet result =
            statement.executeQuery(
                "SELECT relfilenode FROM pg_class WHERE oid = 'public.signer_key'::regclass")) {
      result.next();
      return result.getLong(1);
    }
  }

  private static void admin(String sql) {
    keystore.executeAsAdmin(sql);
  }

  /** Espera a reescrita entrar na fila da trava, olhando o catálogo. */
  private static void waitForLockWait() throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
    while (System.nanoTime() < deadline) {
      try (Connection admin = keystore.admin();
          Statement statement = admin.createStatement();
          ResultSet result =
              statement.executeQuery(
                  "SELECT count(*) FROM pg_stat_activity WHERE usename = 'ks_maintainer'"
                      + " AND wait_event_type = 'Lock'")) {
        result.next();
        if (result.getInt(1) > 0) {
          return;
        }
      }
      Thread.sleep(10);
    }
    throw new IllegalStateException("the rewrite never waited for the lock");
  }

  private static byte[] tableFile() throws Exception {
    return file(path("SELECT pg_relation_filepath('public.signer_key')"));
  }

  private static byte[] fileOf(long relfilenode) throws Exception {
    String current = path("SELECT pg_relation_filepath('public.signer_key')");
    return file(current.substring(0, current.lastIndexOf('/') + 1) + relfilenode);
  }

  private static String path(String query) throws SQLException {
    try (Connection admin = keystore.admin();
        Statement statement = admin.createStatement();
        ResultSet result = statement.executeQuery(query)) {
      result.next();
      return result.getString(1);
    }
  }

  /** Conteúdo de um arquivo do banco, relativo ao diretório de dados; vazio se não existe. */
  private static byte[] file(String relative) throws Exception {
    String dataDirectory = path("SHOW data_directory");
    var result =
        KEYSTORE.execInContainer(
            "sh", "-c", "cat '" + dataDirectory + "/" + relative + "' | base64");
    String encoded = result.getStdout().replaceAll("\\s", "");
    return java.util.Base64.getDecoder().decode(encoded.getBytes(StandardCharsets.US_ASCII));
  }

  private static boolean contains(byte[] haystack, byte[] needle) {
    outer:
    for (int i = 0; i + needle.length <= haystack.length; i++) {
      for (int j = 0; j < needle.length; j++) {
        if (haystack[i + j] != needle[j]) {
          continue outer;
        }
      }
      return true;
    }
    return false;
  }
}
