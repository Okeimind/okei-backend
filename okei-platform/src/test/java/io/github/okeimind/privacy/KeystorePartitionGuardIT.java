package io.github.okeimind.privacy;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.db.KeystorePostgres;
import io.github.okeimind.privacy.internal.keys.KeystorePartitionVerifier;
import io.github.okeimind.privacy.internal.keys.KeystorePartitionVerifier.Finding;
import io.github.okeimind.privacy.internal.keys.KeystorePartitionVerifier.Item;
import io.github.okeimind.privacy.internal.keys.KeystoreRewrite;
import io.github.okeimind.privacy.internal.keys.KeystoreRewrite.Outcome;
import io.github.okeimind.privacy.internal.keys.KeystoreRewrite.Round;
import io.github.okeimind.shared.MutableClock;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Ataque de partição nova sem as proteções, feito pelo dono ({@code ks_migrator}) ou pelo
 * administrador, um por teste, cada um num banco novo do keystore com as migrações reais. A
 * verificação de partições, que roda no começo de cada rodada pelo {@code ks_maintainer}, aponta a
 * partição e o item; a reescrita continua em toda partição que o catálogo lista, inclusive a nova.
 */
@Testcontainers
class KeystorePartitionGuardIT {

  @Container private static final PostgreSQLContainer KEYSTORE = KeystorePostgres.newContainer();

  private static final AtomicInteger DATABASES = new AtomicInteger();
  private static final Path REPORT = Path.of("target", "keystore-partition-guard.txt");

  private static KeystorePostgres keystore;

  private MutableClock clock;
  private String database;
  private String url;

  @BeforeAll
  static void start() throws Exception {
    keystore = KeystorePostgres.migrate(KEYSTORE);
    Files.createDirectories(REPORT.getParent());
    Files.writeString(REPORT, "");
    for (String role : List.of("ks_app", "ks_maintainer", "ks_migrator")) {
      keystore.passwordOf(role);
    }
  }

  @BeforeEach
  void freshDatabase() throws Exception {
    clock = new MutableClock(Instant.parse("2026-12-13T03:00:00.123456Z"), ZoneOffset.UTC);
    database = "okei_keystore_guard_" + DATABASES.incrementAndGet();
    keystore.executeAsAdmin("CREATE DATABASE " + database);
    url = keystore.jdbcUrl().replace("/" + KeystorePostgres.DATABASE, "/" + database);
    Flyway.configure()
        .dataSource(url, KEYSTORE.getUsername(), KEYSTORE.getPassword())
        .locations("classpath:db/keystore")
        .load()
        .migrate();
    admin("INSERT INTO kek VALUES (1, decode(repeat('00', 60), 'hex'), now(), NULL)");
  }

  private DataSource as(String role) throws SQLException {
    PGSimpleDataSource dataSource = new PGSimpleDataSource();
    dataSource.setUrl(url);
    dataSource.setUser(role);
    dataSource.setPassword(keystore.passwordOf(role));
    return dataSource;
  }

  private KeystorePartitionVerifier verifier(SimpleMeterRegistry registry) throws SQLException {
    return new KeystorePartitionVerifier(as("ks_maintainer"), registry);
  }

  private KeystoreRewrite rewrite(SimpleMeterRegistry registry) throws SQLException {
    return new KeystoreRewrite(
        as("ks_maintainer"), clock, registry, KeystoreRewrite.DEFAULT_LOCK_TIMEOUT);
  }

  // Controle

  @Test
  void theSixteenPartitionsOfTheMigrationPassWithoutAlert() throws Exception {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    assertThat(verifier(registry).verify()).isEmpty();
    for (int remainder = 0; remainder < 16; remainder++) {
      assertThat(gauge(registry, Integer.toString(remainder))).isZero();
    }
    assertThat(registry.get(KeystorePartitionVerifier.PLAN_METRIC).gauge().value()).isZero();
    Round round = rewrite(new SimpleMeterRegistry()).run();
    assertThat(round.findings()).isEmpty();
    assertThat(round.allRewritten()).isTrue();
  }

  // (i) DETACH e CREATE TABLE ... PARTITION OF no mesmo resto, sem STATISTICS 0

  @Test
  void partitionRecreatedWithoutStatisticsTargetZeroIsFlaggedAndStillRewritten() throws Exception {
    owner(
        "ALTER TABLE signer_key DETACH PARTITION signer_key_p03",
        "CREATE TABLE signer_key_p03_new PARTITION OF signer_key"
            + " FOR VALUES WITH (MODULUS 16, REMAINDER 3)",
        "GRANT MAINTAIN ON signer_key_p03_new TO ks_maintainer");
    UUID keyRef = insertKey(3);
    assertThat(partitionOf(keyRef)).isEqualTo("signer_key_p03_new");
    long before = relfilenode("signer_key_p03_new");
    long detached = relfilenode("signer_key_p03");
    SimpleMeterRegistry registry = new SimpleMeterRegistry();

    Round round = rewrite(registry).run();

    assertThat(round.findings()).containsExactly(new Finding("3", Item.STATISTICS));
    assertThat(gauge(registry, "3")).isEqualTo(1);
    assertThat(gauge(registry, "4")).isZero();
    assertThat(round.outcome(3))
        .as("reescrita, mas sem contar: a coluna secreta dela tem alvo diferente de 0")
        .contains(Outcome.SECRET_STATISTICS);
    assertThat(round.rewritten()).hasSize(15).doesNotContain("signer_key_p03");
    assertThat(relfilenode("signer_key_p03_new"))
        .as("a partição nova é reescrita")
        .isNotEqualTo(before);
    assertThat(relfilenode("signer_key_p03")).as("a tabela solta não é").isEqualTo(detached);
  }

  // (ii) Privilégio padrão que dá DELETE ao ks_app na partição criada depois

  @Test
  void partitionCreatedUnderADefaultPrivilegeThatGrantsDeleteToTheAppIsFlagged() throws Exception {
    owner(
        "ALTER TABLE signer_key DETACH PARTITION signer_key_p04",
        "CREATE TABLE signer_key_p04_plain PARTITION OF signer_key"
            + " FOR VALUES WITH (MODULUS 16, REMAINDER 4)");
    boolean inherited = appHasAnyPrivilege("signer_key_p04_plain");
    record(
        "privilégio padrão da V1 numa partição criada depois pelo ks_migrator: "
            + (inherited ? "o ks_app recebe privilégio" : "o ks_app não recebe nada"));
    assertThat(inherited).isFalse();

    owner(
        "ALTER TABLE signer_key DETACH PARTITION signer_key_p04_plain",
        "ALTER DEFAULT PRIVILEGES FOR ROLE ks_migrator GRANT DELETE ON TABLES TO ks_app",
        "CREATE TABLE signer_key_p04_new PARTITION OF signer_key"
            + " FOR VALUES WITH (MODULUS 16, REMAINDER 4)",
        "ALTER TABLE signer_key_p04_new ALTER COLUMN wrapped_key SET STATISTICS 0",
        "GRANT MAINTAIN ON signer_key_p04_new TO ks_maintainer");
    UUID keyRef = insertKey(4);
    try (Connection app = as("ks_app").getConnection();
        Statement statement = app.createStatement()) {
      assertThat(statement.executeUpdate("DELETE FROM signer_key_p04_new"))
          .as("o ataque funciona: o ks_app apaga a chave %s sem lápide", keyRef)
          .isEqualTo(1);
    }

    assertThat(verifier(new SimpleMeterRegistry()).verify())
        .containsExactlyInAnyOrder(
            new Finding("4", Item.APP_GRANTS),
            new Finding(KeystorePartitionVerifier.PARENT, Item.DEFAULT_PRIVILEGES));
  }

  // (iii) Partição sem MAINTAIN do ks_maintainer

  @Test
  void partitionWithoutMaintainIsFlaggedFailsTheRewriteAndFallsIntoTheOverdueAlert()
      throws Exception {
    owner(
        "ALTER TABLE signer_key DETACH PARTITION signer_key_p05",
        "CREATE TABLE signer_key_p05_new PARTITION OF signer_key"
            + " FOR VALUES WITH (MODULUS 16, REMAINDER 5)",
        "ALTER TABLE signer_key_p05_new ALTER COLUMN wrapped_key SET STATISTICS 0");
    insertKey(5);
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    KeystoreRewrite rewrite = rewrite(registry);

    Round round = rewrite.run();

    assertThat(round.findings()).containsExactly(new Finding("5", Item.MAINTAIN));
    assertThat(round.outcome(5)).contains(Outcome.NOT_REWRITTEN);
    assertThat(round.rewritten()).hasSize(15);

    clock.advance(Duration.ofHours(24));
    Round late = rewrite.run();
    assertThat(late.outcome(5)).contains(Outcome.NOT_REWRITTEN);
    assertThat(late.overdue()).containsExactly("5");
  }

  // (iv) ATTACH PARTITION de tabela comum

  @Test
  void plainTableAttachedAsAPartitionIsFlagged() throws Exception {
    owner("ALTER TABLE signer_key DETACH PARTITION signer_key_p06");
    admin(
        "CREATE TABLE attached_plain (key_ref uuid NOT NULL, account_id uuid NOT NULL,"
            + " environment text NOT NULL, wrapped_key bytea NOT NULL, kek_version integer"
            + " NOT NULL, created_at timestamptz NOT NULL,"
            + " CONSTRAINT signer_key_environment_check"
            + " CHECK (environment IN ('production', 'sandbox')),"
            + " CONSTRAINT signer_key_wrapped_key_check CHECK (octet_length(wrapped_key) = 60))");
    admin(
        "ALTER TABLE signer_key ATTACH PARTITION attached_plain"
            + " FOR VALUES WITH (MODULUS 16, REMAINDER 6)");

    List<Finding> findings = verifier(new SimpleMeterRegistry()).verify();

    assertThat(findings)
        .containsExactlyInAnyOrder(
            new Finding("6", Item.STATISTICS),
            new Finding("6", Item.OWNER),
            new Finding("6", Item.MAINTAIN));
  }

  // (v) Resto sem partição

  @Test
  void removedPartitionLeavesItsRemainderWithoutPartitionAndTheCheckPointsToIt() throws Exception {
    owner("ALTER TABLE signer_key DETACH PARTITION signer_key_p15", "DROP TABLE signer_key_p15");

    try (Connection app = as("ks_app").getConnection();
        PreparedStatement insert = insertStatement(app, keyRefIn(15))) {
      assertThat(sqlState(insert::executeUpdate)).isEqualTo("23514");
    }
    assertThat(verifier(new SimpleMeterRegistry()).verify())
        .containsExactly(new Finding("15", Item.MISSING));
  }

  // Módulo e restos fora da lista

  @Test
  void partitionsWithAnotherModulusAreFlaggedAndTheirRemainderIsMissing() throws Exception {
    owner(
        "ALTER TABLE signer_key DETACH PARTITION signer_key_p07",
        "CREATE TABLE half_low_p07 PARTITION OF signer_key"
            + " FOR VALUES WITH (MODULUS 32, REMAINDER 7)",
        "CREATE TABLE half_high_p07 PARTITION OF signer_key"
            + " FOR VALUES WITH (MODULUS 32, REMAINDER 23)",
        "ALTER TABLE half_low_p07 ALTER COLUMN wrapped_key SET STATISTICS 0",
        "ALTER TABLE half_high_p07 ALTER COLUMN wrapped_key SET STATISTICS 0",
        "GRANT MAINTAIN ON half_low_p07, half_high_p07 TO ks_maintainer");

    Round round = rewrite(new SimpleMeterRegistry()).run();

    assertThat(round.findings())
        .containsExactlyInAnyOrder(
            new Finding("other", Item.BOUND),
            new Finding("other", Item.BOUND),
            new Finding("7", Item.MISSING));
    assertThat(round.rewritten()).contains("half_low_p07", "half_high_p07");
  }

  // Privilégio de coluna e privilégio a mais

  /**
   * Ataque pelo dono com grant de coluna: {@code GRANT UPDATE (wrapped_key)} numa partição deixa o
   * {@code ks_app} sobrescrever as chaves dela sem lápide, com um {@code UPDATE} sem filtro (que
   * não pede {@code SELECT}). A verificação compara os privilégios de tabela e de coluna com a
   * matriz e aponta a partição.
   */
  @Test
  void columnGrantToTheAppOnAPartitionIsFlagged() throws Exception {
    UUID keyRef = insertKey(7);
    owner("GRANT UPDATE (wrapped_key) ON signer_key_p07 TO ks_app");
    try (Connection app = as("ks_app").getConnection();
        Statement statement = app.createStatement()) {
      assertThat(
              statement.executeUpdate(
                  "UPDATE signer_key_p07 SET wrapped_key = decode(repeat('00', 60), 'hex')"))
          .as("o ataque funciona: o ks_app sobrescreve a chave %s sem lápide", keyRef)
          .isEqualTo(1);
    }

    assertThat(verifier(new SimpleMeterRegistry()).verify())
        .containsExactly(new Finding("7", Item.APP_GRANTS));
  }

  /** Na pai, o {@code ks_app} tem só {@code SELECT} e {@code INSERT} de tabela. */
  @Test
  void extraGrantToTheAppOnTheParentIsFlagged() throws Exception {
    owner("GRANT UPDATE (account_id) ON signer_key TO ks_app");
    assertThat(verifier(new SimpleMeterRegistry()).verify())
        .containsExactly(new Finding(KeystorePartitionVerifier.PARENT, Item.APP_GRANTS));

    owner(
        "REVOKE UPDATE (account_id) ON signer_key FROM ks_app",
        "GRANT DELETE ON signer_key TO ks_app");
    assertThat(verifier(new SimpleMeterRegistry()).verify())
        .containsExactly(new Finding(KeystorePartitionVerifier.PARENT, Item.APP_GRANTS));
  }

  /** Privilégio de outro papel fora da matriz, de tabela ou de coluna, também é desvio. */
  @Test
  void grantToAnotherRoleOutsideTheMatrixIsFlagged() throws Exception {
    owner(
        "GRANT SELECT ON signer_key_p05 TO ks_maintainer",
        "GRANT SELECT (wrapped_key) ON signer_key_p06 TO ks_maintainer");
    assertThat(verifier(new SimpleMeterRegistry()).verify())
        .containsExactlyInAnyOrder(
            new Finding("5", Item.EXTRA_GRANTS), new Finding("6", Item.EXTRA_GRANTS));
  }

  // Caminhos por DDL do dono fora da matriz de grants

  /** Privilégio com opção de repasse é desvio, mesmo quando o privilégio em si é o esperado. */
  @Test
  void grantWithGrantOptionIsFlagged() throws Exception {
    owner(
        "GRANT MAINTAIN ON signer_key_p07 TO ks_maintainer WITH GRANT OPTION",
        "GRANT SELECT ON signer_key TO ks_app WITH GRANT OPTION");
    assertThat(verifier(new SimpleMeterRegistry()).verify())
        .containsExactlyInAnyOrder(
            new Finding("7", Item.EXTRA_GRANTS),
            new Finding(KeystorePartitionVerifier.PARENT, Item.APP_GRANTS));
  }

  /**
   * Visão atualizável do dono sobre uma partição, com {@code DELETE} ao {@code ks_app}: ele apaga
   * as chaves sem lápide pela visão. A verificação aponta a visão na partição.
   */
  @Test
  void updatableViewOverAPartitionIsFlagged() throws Exception {
    insertKey(7);
    owner(
        "CREATE VIEW okei_view_p07 AS SELECT * FROM signer_key_p07",
        "GRANT SELECT, DELETE ON okei_view_p07 TO ks_app");
    try (Connection app = as("ks_app").getConnection();
        Statement statement = app.createStatement()) {
      assertThat(statement.executeUpdate("DELETE FROM okei_view_p07"))
          .as("o ataque funciona: o ks_app apaga sem lápide pela visão")
          .isEqualTo(1);
    }
    assertThat(verifier(new SimpleMeterRegistry()).verify())
        .containsExactly(new Finding("7", Item.DEPENDENT_VIEW));
  }

  /**
   * Função {@code SECURITY DEFINER} do dono que apaga uma partição, com {@code EXECUTE} ao {@code
   * ks_app}: ele apaga as chaves sem lápide. A verificação aponta a função, na pai.
   */
  @Test
  void securityDefinerFunctionTheAppExecutesIsFlagged() throws Exception {
    insertKey(7);
    owner(
        "CREATE FUNCTION okei_wipe_p07() RETURNS bigint LANGUAGE sql SECURITY DEFINER"
            + " SET search_path = pg_catalog, pg_temp"
            + " AS $$ WITH d AS (DELETE FROM public.signer_key_p07 RETURNING 1)"
            + " SELECT count(*) FROM d $$",
        "REVOKE ALL ON FUNCTION okei_wipe_p07() FROM PUBLIC",
        "GRANT EXECUTE ON FUNCTION okei_wipe_p07() TO ks_app");
    try (Connection app = as("ks_app").getConnection();
        Statement statement = app.createStatement();
        ResultSet result = statement.executeQuery("SELECT okei_wipe_p07()")) {
      result.next();
      assertThat(result.getLong(1)).as("o ataque funciona pela função").isEqualTo(1);
    }
    assertThat(verifier(new SimpleMeterRegistry()).verify())
        .containsExactly(new Finding(KeystorePartitionVerifier.PARENT, Item.APP_FUNCTIONS));
  }

  // Outros caminhos de estatística da wrapped_key

  /**
   * Índice de expressão, estatística estendida e subpartição guardam valores das colunas por fora
   * do alvo de estatística da coluna. A verificação aponta cada um.
   */
  @Test
  void expressionIndexExtendedStatisticsAndSubpartitionAreFlagged() throws Exception {
    owner(
        "CREATE INDEX okei_expression ON signer_key_p08 ((substr(wrapped_key, 1, 4)))",
        "CREATE STATISTICS okei_extended ON account_id, environment FROM signer_key_p09",
        "ALTER TABLE signer_key DETACH PARTITION signer_key_p05",
        "CREATE TABLE signer_key_p05_tree PARTITION OF signer_key"
            + " FOR VALUES WITH (MODULUS 16, REMAINDER 5) PARTITION BY HASH (key_ref)",
        "ALTER TABLE signer_key_p05_tree ALTER COLUMN wrapped_key SET STATISTICS 0",
        "GRANT MAINTAIN ON signer_key_p05_tree TO ks_maintainer");

    assertThat(verifier(new SimpleMeterRegistry()).verify())
        .containsExactlyInAnyOrder(
            new Finding("8", Item.EXPRESSION_INDEX),
            new Finding("9", Item.EXTENDED_STATISTICS),
            new Finding("5", Item.SUBPARTITION));
  }

  /** O ajuste de plano em maiúsculas vale o mesmo e não é desvio. */
  @Test
  void planSettingInUpperCaseIsNotAFinding() throws Exception {
    try {
      admin("ALTER ROLE ks_app SET plan_cache_mode = 'FORCE_CUSTOM_PLAN'");
      assertThat(verifier(new SimpleMeterRegistry()).verify()).isEmpty();
    } finally {
      admin("ALTER ROLE ks_app SET plan_cache_mode = 'force_custom_plan'");
    }
  }

  // Ajuste de plano do ks_app

  /**
   * O ajuste {@code plan_cache_mode = force_custom_plan} do {@code ks_app} mora no catálogo da
   * instância e se perde sem aviso (papel recriado, troca de instância, ajuste só deste banco). A
   * verificação do começo da rodada aponta a perda e a troca por um ajuste do banco, com alerta e
   * métrica próprios; com o ajuste de volta, nada.
   */
  @Test
  void runtimeRoleThatLostItsCustomPlanSettingIsFlagged() throws Exception {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    KeystorePartitionVerifier verifier = verifier(registry);
    Finding lost = new Finding(KeystorePartitionVerifier.APP, Item.PLAN_CACHE_MODE);
    try {
      admin("ALTER ROLE ks_app RESET plan_cache_mode");
      assertThat(verifier.verify()).containsExactly(lost);
      assertThat(registry.get(KeystorePartitionVerifier.PLAN_METRIC).gauge().value()).isEqualTo(1);

      admin("ALTER ROLE ks_app SET plan_cache_mode = 'force_custom_plan'");
      admin("ALTER ROLE ks_app IN DATABASE " + database + " SET plan_cache_mode = 'auto'");
      assertThat(verifier.verify())
          .as("ajuste do banco que troca o do papel")
          .containsExactly(lost);
    } finally {
      admin("ALTER ROLE ks_app SET plan_cache_mode = 'force_custom_plan'");
      admin("ALTER ROLE ks_app IN DATABASE " + database + " RESET plan_cache_mode");
    }
    assertThat(verifier.verify()).isEmpty();
    assertThat(registry.get(KeystorePartitionVerifier.PLAN_METRIC).gauge().value()).isZero();
  }

  // Apoio

  private void owner(String... statements) throws SQLException {
    try (Connection admin = admin();
        Statement statement = admin.createStatement()) {
      admin.setAutoCommit(false);
      statement.execute("SET LOCAL ROLE ks_migrator");
      for (String sql : statements) {
        statement.execute(sql);
      }
      admin.commit();
    }
  }

  private Connection admin() throws SQLException {
    return DriverManager.getConnection(url, KEYSTORE.getUsername(), KEYSTORE.getPassword());
  }

  private void admin(String sql) throws SQLException {
    try (Connection admin = admin();
        Statement statement = admin.createStatement()) {
      statement.execute(sql);
    }
  }

  private UUID insertKey(int remainder) throws SQLException {
    UUID keyRef = keyRefIn(remainder);
    try (Connection app = as("ks_app").getConnection();
        PreparedStatement insert = insertStatement(app, keyRef)) {
      insert.executeUpdate();
    }
    return keyRef;
  }

  private static PreparedStatement insertStatement(Connection app, UUID keyRef)
      throws SQLException {
    PreparedStatement insert =
        app.prepareStatement(
            "INSERT INTO signer_key"
                + " (key_ref, account_id, environment, wrapped_key, kek_version, created_at)"
                + " VALUES (?, ?, 'sandbox', ?, 1, ?)");
    insert.setObject(1, keyRef);
    insert.setObject(2, UUID.randomUUID());
    insert.setBytes(3, TestMasterKeys.randomBytes(60));
    insert.setTimestamp(4, Timestamp.from(Instant.parse("2026-12-13T03:00:00Z")));
    return insert;
  }

  private UUID keyRefIn(int remainder) throws SQLException {
    try (Connection admin = admin();
        PreparedStatement statement =
            admin.prepareStatement(
                "SELECT satisfies_hash_partition(?::regclass, 16, ?, ?::uuid)")) {
      // O resto do hash não depende de qual partição existe: calculado sobre a tabela pai.
      statement.setString(1, "public.signer_key");
      while (true) {
        UUID candidate = UUID.randomUUID();
        statement.setInt(2, remainder);
        statement.setObject(3, candidate);
        try (ResultSet result = statement.executeQuery()) {
          result.next();
          if (result.getBoolean(1)) {
            return candidate;
          }
        }
      }
    }
  }

  private String partitionOf(UUID keyRef) throws SQLException {
    try (Connection admin = admin();
        PreparedStatement statement =
            admin.prepareStatement(
                "SELECT tableoid::regclass::text FROM signer_key WHERE key_ref = ?")) {
      statement.setObject(1, keyRef);
      try (ResultSet result = statement.executeQuery()) {
        result.next();
        return result.getString(1);
      }
    }
  }

  private long relfilenode(String relation) throws SQLException {
    try (Connection admin = admin();
        PreparedStatement statement =
            admin.prepareStatement("SELECT pg_relation_filenode(?::regclass)")) {
      statement.setString(1, relation);
      try (ResultSet result = statement.executeQuery()) {
        result.next();
        return result.getLong(1);
      }
    }
  }

  private boolean appHasAnyPrivilege(String relation) throws SQLException {
    try (Connection admin = admin();
        PreparedStatement statement =
            admin.prepareStatement(
                "SELECT has_table_privilege('ks_app', ?::regclass,"
                    + " 'SELECT, INSERT, UPDATE, DELETE, TRUNCATE, REFERENCES, TRIGGER, MAINTAIN')")) {
      statement.setString(1, relation);
      try (ResultSet result = statement.executeQuery()) {
        result.next();
        return result.getBoolean(1);
      }
    }
  }

  private static double gauge(SimpleMeterRegistry registry, String partition) {
    return registry
        .get(KeystorePartitionVerifier.METRIC)
        .tags("partition", partition)
        .gauge()
        .value();
  }

  private static void record(String line) throws Exception {
    Files.writeString(REPORT, line + "\n", StandardOpenOption.APPEND);
  }

  @FunctionalInterface
  private interface SqlAction {
    void run() throws SQLException;
  }

  private static String sqlState(SqlAction action) {
    try {
      action.run();
    } catch (SQLException e) {
      return e.getSQLState();
    }
    return "no error";
  }
}
