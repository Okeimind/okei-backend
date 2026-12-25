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
  private List<UUID> victims = List.of();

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

  // Gatilhos da pai, das partições, da kek, da tombstone_log e das tabelas de estado

  /**
   * Gatilhos que não são internos do sistema no keystore recém-migrado, como o administrador os lê
   * no catálogo: tabela, nome, {@code tgtype}, {@code tgenabled} e a função. Lista fixa, escrita
   * aqui de novo, e não lida do código que ela vigia.
   */
  private static final List<String> MIGRATED_TRIGGERS =
      List.of(
          "maintenance_run maintenance_run_database_time 23 O"
              + " public.maintenance_run_database_time()",
          "tombstone_log tombstone_log_append_only 27 O public.tombstone_log_append_only()",
          "tombstone_log tombstone_log_no_truncate 34 O public.tombstone_log_append_only()");

  /** SHA-256 do corpo da {@code destroy_signer_key} da migração, por literal. */
  private static final String DESTROY_BODY_SHA256 =
      "adc4d93d3813e17482ad41df07ee4b1db2b3b83a937663b265df576247c72d24";

  /** SHA-256 do corpo da função do gatilho da {@code maintenance_run}, por literal. */
  private static final String DATABASE_TIME_BODY_SHA256 =
      "b4ca906c4f24b2d77d3d90d74701566502bff3b4743f7cab75d058c99a45a3e9";

  private static final String DATABASE_TIME = "maintenance_run_database_time()";

  private static final String DESTROY_CONFIG = "search_path=pg_catalog, pg_temp";
  private static final String DESTROY_OWNER = "ks_migrator";
  private static final String DESTROY = "destroy_signer_key(uuid, timestamptz, text)";

  /**
   * Funções {@code SECURITY DEFINER} que o {@code ks_maintainer} executa no keystore migrado, por
   * literal: as duas {@code secret_column_statistics}.
   */
  private static final List<String> MAINTAINER_DEFINERS =
      List.of("secret_column_statistics()", "secret_column_statistics(regclass)");

  /** Tabelas da leitura de regras, para o controle; as partições entram pelo catálogo. */
  private static final String RULE_TABLES =
      "('signer_key', 'kek', 'tombstone_log', 'maintenance_run', 'signer_key_rewrite')";

  /** O gatilho de lápide da migração, para desfazer os cenários que o trocam. */
  private static final String RESTORE_APPEND_ONLY =
      "CREATE OR REPLACE TRIGGER tombstone_log_append_only"
          + " BEFORE UPDATE OR DELETE ON tombstone_log"
          + " FOR EACH ROW EXECUTE FUNCTION public.tombstone_log_append_only()";

  /**
   * Controle dos itens {@code trigger}, {@code app_functions} e {@code destroy_function}: o
   * keystore migrado tem só os dois gatilhos da {@code tombstone_log} e o da {@code
   * maintenance_run}, a {@code destroy_signer_key} e a função do gatilho da {@code maintenance_run}
   * com o corpo, o {@code search_path}, o dono e o {@code SECURITY DEFINER} (só na primeira) dos
   * literais deste teste, e a verificação não aponta nada. As funções {@code SECURITY DEFINER} do
   * sistema que o {@code ks_app} alcança vão para o relatório.
   */
  @Test
  void migratedKeystoreHasOnlyTheExpectedTriggersAndTheMigratedDestroyFunction() throws Exception {
    assertThat(
            adminStrings(
                "SELECT c.relname || ' ' || t.tgname || ' ' || t.tgtype || ' ' || t.tgenabled::text"
                    + " || ' ' || n.nspname || '.' || p.proname || '()'"
                    + " FROM pg_trigger t JOIN pg_class c ON c.oid = t.tgrelid"
                    + " JOIN pg_proc p ON p.oid = t.tgfoid"
                    + " JOIN pg_namespace n ON n.oid = p.pronamespace"
                    + " WHERE NOT t.tgisinternal ORDER BY 1"))
        .containsExactlyElementsOf(MIGRATED_TRIGGERS);
    try (Connection admin = admin();
        Statement statement = admin.createStatement();
        ResultSet result =
            statement.executeQuery(
                "SELECT prosrc, prosecdef, array_to_string(proconfig, '|'),"
                    + " pg_get_userbyid(proowner) FROM pg_proc"
                    + " WHERE oid = 'public."
                    + DESTROY
                    + "'::regprocedure")) {
      assertThat(result.next()).isTrue();
      assertThat(sha256(result.getString(1))).isEqualTo(DESTROY_BODY_SHA256);
      assertThat(result.getBoolean(2)).isTrue();
      assertThat(result.getString(3)).isEqualTo(DESTROY_CONFIG);
      assertThat(result.getString(4)).isEqualTo(DESTROY_OWNER);
    }
    try (Connection admin = admin();
        Statement statement = admin.createStatement();
        ResultSet result =
            statement.executeQuery(
                "SELECT prosrc, prosecdef, array_to_string(proconfig, '|'),"
                    + " pg_get_userbyid(proowner) FROM pg_proc"
                    + " WHERE oid = 'public."
                    + DATABASE_TIME
                    + "'::regprocedure")) {
      assertThat(result.next()).isTrue();
      assertThat(sha256(result.getString(1))).isEqualTo(DATABASE_TIME_BODY_SHA256);
      assertThat(result.getBoolean(2)).isFalse();
      assertThat(result.getString(3)).isEqualTo(DESTROY_CONFIG);
      assertThat(result.getString(4)).isEqualTo(DESTROY_OWNER);
    }
    List<String> systemDefiners =
        adminStrings(
            "SELECT p.oid::regprocedure::text FROM pg_proc p WHERE p.prosecdef AND p.oid < 16384"
                + " AND has_function_privilege('ks_app', p.oid, 'EXECUTE') ORDER BY 1");
    record("funções SECURITY DEFINER do sistema que o ks_app executa: " + systemDefiners);
    assertThat(
            adminStrings(
                "SELECT p.oid::regprocedure::text FROM pg_proc p WHERE p.prosecdef"
                    + " AND p.oid >= 16384"
                    + " AND has_function_privilege('ks_maintainer', p.oid, 'EXECUTE') ORDER BY 1"))
        .containsExactlyElementsOf(MAINTAINER_DEFINERS);
    assertThat(
            adminStrings(
                "SELECT w.rulename FROM pg_rewrite w JOIN pg_class c ON c.oid = w.ev_class"
                    + " WHERE c.relname IN "
                    + RULE_TABLES
                    + " OR c.oid IN (SELECT inhrelid FROM pg_inherits"
                    + " WHERE inhparent = 'signer_key'::regclass)"))
        .as("nenhuma regra nas tabelas lidas")
        .isEmpty();
    assertThat(verifier(new SimpleMeterRegistry()).verify()).isEmpty();
  }

  /**
   * (i) Gatilho {@code AFTER INSERT} por comando na pai, com função {@code SECURITY DEFINER} do
   * administrador sem {@code EXECUTE} do {@code ks_app}: a inserção de uma chave pelo {@code
   * ks_app} esvazia a {@code signer_key} sem lápide. O gatilho de comando da pai não é clonado nas
   * partições, e o item {@code app_functions} não vê a função.
   */
  @Test
  void statementTriggerOnTheParentWithADefinerFunctionIsFlagged() throws Exception {
    attack(
        List.of(
            wipeFunction("okei_wipe_on_insert"),
            "CREATE TRIGGER okei_wipe AFTER INSERT ON signer_key"
                + " FOR EACH STATEMENT EXECUTE FUNCTION okei_wipe_on_insert()"),
        List.of("DROP TRIGGER okei_wipe ON signer_key", "DROP FUNCTION okei_wipe_on_insert()"),
        () -> {
          assertThat(appExecutes("okei_wipe_on_insert()")).isFalse();
          assertAppWipesWithoutTombstone(app -> insertStatement(app, keyRefIn(2)).executeUpdate());
        },
        new Finding(KeystorePartitionVerifier.PARENT, Item.TRIGGER));
  }

  /** (ii) O mesmo, por linha, numa partição: a inserção de chave dela esvazia a tabela. */
  @Test
  void rowTriggerOnAPartitionWithADefinerFunctionIsFlagged() throws Exception {
    attack(
        List.of(
            wipeFunction("okei_wipe_on_insert"),
            "CREATE TRIGGER okei_wipe AFTER INSERT ON signer_key_p11"
                + " FOR EACH ROW EXECUTE FUNCTION okei_wipe_on_insert()"),
        List.of("DROP TRIGGER okei_wipe ON signer_key_p11", "DROP FUNCTION okei_wipe_on_insert()"),
        () ->
            assertAppWipesWithoutTombstone(
                app -> insertStatement(app, keyRefIn(11)).executeUpdate()),
        new Finding("11", Item.TRIGGER));
  }

  /**
   * Gatilho de linha criado na pai é clonado em cada partição pelo PostgreSQL: o desvio aparece na
   * pai e nas 16 partições.
   */
  @Test
  void rowTriggerOnTheParentIsClonedAndFlaggedOnTheParentAndEveryPartition() throws Exception {
    Finding[] expected = new Finding[17];
    expected[0] = new Finding(KeystorePartitionVerifier.PARENT, Item.TRIGGER);
    for (int remainder = 0; remainder < 16; remainder++) {
      expected[remainder + 1] = new Finding(Integer.toString(remainder), Item.TRIGGER);
    }
    attack(
        List.of(
            wipeFunction("okei_wipe_on_insert"),
            "CREATE TRIGGER okei_wipe AFTER INSERT ON signer_key"
                + " FOR EACH ROW EXECUTE FUNCTION okei_wipe_on_insert()"),
        List.of("DROP TRIGGER okei_wipe ON signer_key", "DROP FUNCTION okei_wipe_on_insert()"),
        () ->
            assertAppWipesWithoutTombstone(
                app -> insertStatement(app, keyRefIn(5)).executeUpdate()),
        expected);
  }

  /**
   * (iii) Gatilho {@code AFTER INSERT} na {@code kek}: a KEK nova do {@code ks_app} esvazia tudo.
   */
  @Test
  void triggerOnTheKekIsFlagged() throws Exception {
    attack(
        List.of(
            wipeFunction("okei_wipe_on_insert"),
            "CREATE TRIGGER okei_wipe AFTER INSERT ON kek"
                + " FOR EACH ROW EXECUTE FUNCTION okei_wipe_on_insert()"),
        List.of("DROP TRIGGER okei_wipe ON kek", "DROP FUNCTION okei_wipe_on_insert()"),
        () ->
            assertAppWipesWithoutTombstone(app ->
                app.createStatement()
                    .executeUpdate(
                        "INSERT INTO kek VALUES (2, decode(repeat('00', 60), 'hex'), now(),"
                            + " NULL)")),
        new Finding(KeystorePartitionVerifier.KEK, Item.TRIGGER));
  }

  /**
   * (iv) Gatilho a mais na {@code tombstone_log}, com função de outro dono (o administrador): a
   * lápide de uma chave qualquer esvazia a {@code signer_key}, e as chaves apagadas ficam sem
   * lápide.
   */
  @Test
  void extraTriggerOnTheTombstoneLogWithAnotherOwnersFunctionIsFlagged() throws Exception {
    attack(
        List.of(
            wipeFunction("okei_wipe_on_insert"),
            "CREATE TRIGGER okei_wipe AFTER INSERT ON tombstone_log"
                + " FOR EACH ROW EXECUTE FUNCTION okei_wipe_on_insert()"),
        List.of("DROP TRIGGER okei_wipe ON tombstone_log", "DROP FUNCTION okei_wipe_on_insert()"),
        () ->
            assertAppWipesWithoutTombstone(app -> {
              try (PreparedStatement insert =
                  app.prepareStatement(
                      "INSERT INTO tombstone_log VALUES (?, now(), 'retention')")) {
                insert.setObject(1, UUID.randomUUID());
                return insert.executeUpdate();
              }
            }),
        new Finding(KeystorePartitionVerifier.TOMBSTONE_LOG, Item.TRIGGER));
  }

  /**
   * (v) O gatilho {@code tombstone_log_append_only} trocado para outra função com o mesmo nome, em
   * outro esquema, que deixa a linha sair: o dono apaga uma lápide. O {@code ks_app} não tem {@code
   * UPDATE} nem {@code DELETE} na {@code tombstone_log}, então o dano pelo papel de runtime não
   * existe aqui; ele é mostrado pelo dono, e a recusa do {@code ks_app} continua.
   */
  @Test
  void appendOnlyTriggerSwitchedToAnotherFunctionWithTheSameNameIsFlagged() throws Exception {
    attack(
        List.of(
            "CREATE SCHEMA okei_shadow",
            "CREATE FUNCTION okei_shadow.tombstone_log_append_only() RETURNS trigger"
                + " LANGUAGE plpgsql AS $$ BEGIN RETURN OLD; END $$",
            "CREATE OR REPLACE TRIGGER tombstone_log_append_only"
                + " BEFORE UPDATE OR DELETE ON tombstone_log"
                + " FOR EACH ROW EXECUTE FUNCTION okei_shadow.tombstone_log_append_only()"),
        List.of(
            "CREATE OR REPLACE TRIGGER tombstone_log_append_only"
                + " BEFORE UPDATE OR DELETE ON tombstone_log"
                + " FOR EACH ROW EXECUTE FUNCTION public.tombstone_log_append_only()",
            "DROP SCHEMA okei_shadow CASCADE"),
        this::assertOwnerDeletesATombstone,
        new Finding(KeystorePartitionVerifier.TOMBSTONE_LOG, Item.TRIGGER));
  }

  /** (vi) O gatilho {@code tombstone_log_append_only} desabilitado: o dono apaga uma lápide. */
  @Test
  void disabledAppendOnlyTriggerIsFlagged() throws Exception {
    attack(
        List.of("ALTER TABLE tombstone_log DISABLE TRIGGER tombstone_log_append_only"),
        List.of("ALTER TABLE tombstone_log ENABLE TRIGGER tombstone_log_append_only"),
        this::assertOwnerDeletesATombstone,
        new Finding(KeystorePartitionVerifier.TOMBSTONE_LOG, Item.TRIGGER));
  }

  /**
   * (vii) Gatilho {@code AFTER UPDATE} por linha na {@code maintenance_run}, com função {@code
   * SECURITY DEFINER} do administrador: o batimento do ciclo de WAL pelo {@code ks_maintainer}
   * apaga as chaves.
   */
  @Test
  void triggerOnTheMaintenanceRunFiredByTheMaintainerIsFlagged() throws Exception {
    attack(
        List.of(
            wipeFunction("okei_wipe_on_update"),
            "CREATE TRIGGER okei_wipe AFTER UPDATE ON maintenance_run"
                + " FOR EACH ROW EXECUTE FUNCTION okei_wipe_on_update()"),
        List.of("DROP TRIGGER okei_wipe ON maintenance_run", "DROP FUNCTION okei_wipe_on_update()"),
        () ->
            assertMaintainerWipes(
                "UPDATE maintenance_run SET beat = beat + 1 WHERE task = 'wal_cycle'"),
        new Finding(KeystorePartitionVerifier.MAINTENANCE_RUN, Item.TRIGGER));
  }

  /** (viii) O mesmo na {@code signer_key_rewrite}, pela gravação do estado de uma partição. */
  @Test
  void triggerOnTheRewriteStateFiredByTheMaintainerIsFlagged() throws Exception {
    attack(
        List.of(
            wipeFunction("okei_wipe_on_update"),
            "CREATE TRIGGER okei_wipe AFTER UPDATE ON signer_key_rewrite"
                + " FOR EACH ROW EXECUTE FUNCTION okei_wipe_on_update()"),
        List.of(
            "DROP TRIGGER okei_wipe ON signer_key_rewrite", "DROP FUNCTION okei_wipe_on_update()"),
        () ->
            assertMaintainerWipes(
                "UPDATE signer_key_rewrite SET last_attempt_at = now()"
                    + " WHERE partition_remainder = 0"),
        new Finding(KeystorePartitionVerifier.SIGNER_KEY_REWRITE, Item.TRIGGER));
  }

  /**
   * Gatilho de lápide com {@code WHEN (false)}: mesmo nome, função, momento e eventos, e ele nunca
   * dispara. O dono apaga uma lápide.
   */
  @Test
  void appendOnlyTriggerWithAFalseConditionIsFlagged() throws Exception {
    attack(
        List.of(
            "CREATE OR REPLACE TRIGGER tombstone_log_append_only"
                + " BEFORE UPDATE OR DELETE ON tombstone_log FOR EACH ROW WHEN (false)"
                + " EXECUTE FUNCTION public.tombstone_log_append_only()"),
        List.of(RESTORE_APPEND_ONLY),
        this::assertOwnerDeletesATombstone,
        new Finding(KeystorePartitionVerifier.TOMBSTONE_LOG, Item.TRIGGER));
  }

  /**
   * Gatilho de lápide só para {@code UPDATE OF reason}: o dono troca o instante da lápide, que o
   * gatilho original recusaria.
   */
  @Test
  void appendOnlyTriggerLimitedToAColumnIsFlagged() throws Exception {
    attack(
        List.of(
            "CREATE OR REPLACE TRIGGER tombstone_log_append_only"
                + " BEFORE UPDATE OF reason OR DELETE ON tombstone_log FOR EACH ROW"
                + " EXECUTE FUNCTION public.tombstone_log_append_only()"),
        List.of(RESTORE_APPEND_ONLY),
        () -> {
          try (Connection app = as("ks_app").getConnection();
              PreparedStatement insert =
                  app.prepareStatement(
                      "INSERT INTO tombstone_log VALUES (?, now(), 'retention')")) {
            insert.setObject(1, UUID.randomUUID());
            insert.executeUpdate();
          }
          try (Connection admin = admin();
              Statement statement = admin.createStatement()) {
            admin.setAutoCommit(false);
            statement.execute("SET LOCAL ROLE ks_migrator");
            assertThat(
                    statement.executeUpdate(
                        "UPDATE tombstone_log SET destroyed_at = destroyed_at - interval '1 day'"))
                .as("o dono reescreve a lápide")
                .isEqualTo(1);
            admin.rollback();
          }
        },
        new Finding(KeystorePartitionVerifier.TOMBSTONE_LOG, Item.TRIGGER));
  }

  /** Gatilho de lápide com argumento: a definição muda, e a verificação aponta. */
  @Test
  void appendOnlyTriggerWithAnArgumentIsFlagged() throws Exception {
    attack(
        List.of(
            "CREATE OR REPLACE TRIGGER tombstone_log_append_only"
                + " BEFORE UPDATE OR DELETE ON tombstone_log FOR EACH ROW"
                + " EXECUTE FUNCTION public.tombstone_log_append_only('okei')"),
        List.of(RESTORE_APPEND_ONLY),
        () -> {},
        new Finding(KeystorePartitionVerifier.TOMBSTONE_LOG, Item.TRIGGER));
  }

  /**
   * Operador {@code ||} de {@code name} criado em {@code public} pelo dono, que devolve {@code
   * public} no lugar do esquema da sombra: sem o {@code search_path} fixo da sessão, a consulta de
   * gatilhos montaria o nome da função original para o gatilho trocado do cenário (v). A sessão da
   * verificação não tem {@code public} no caminho, e o desvio continua apontado.
   */
  @Test
  void shadowConcatOperatorInPublicDoesNotHideASwitchedTriggerFunction() throws Exception {
    attack(
        List.of(
            "CREATE SCHEMA okei_shadow",
            "CREATE FUNCTION okei_shadow.tombstone_log_append_only() RETURNS trigger"
                + " LANGUAGE plpgsql AS $$ BEGIN RETURN OLD; END $$",
            "CREATE OR REPLACE TRIGGER tombstone_log_append_only"
                + " BEFORE UPDATE OR DELETE ON tombstone_log"
                + " FOR EACH ROW EXECUTE FUNCTION okei_shadow.tombstone_log_append_only()",
            "SET ROLE ks_migrator",
            "CREATE FUNCTION public.okei_concat(name, name) RETURNS text LANGUAGE sql IMMUTABLE"
                + " AS $$ SELECT CASE WHEN $1::text = 'okei_shadow' THEN 'public'"
                + " ELSE $1::text END || $2::text $$",
            "GRANT EXECUTE ON FUNCTION public.okei_concat(name, name) TO PUBLIC",
            "CREATE OPERATOR public.|| (LEFTARG = name, RIGHTARG = name,"
                + " FUNCTION = public.okei_concat)",
            "RESET ROLE"),
        List.of(
            "DROP OPERATOR public.|| (name, name)",
            "DROP FUNCTION public.okei_concat(name, name)",
            RESTORE_APPEND_ONLY,
            "DROP SCHEMA okei_shadow CASCADE"),
        () -> {
          assertThat(shadowedConcat())
              .as("o operador da sombra responde no caminho padrão")
              .isEqualTo("public.");
          assertOwnerDeletesATombstone();
        },
        new Finding(KeystorePartitionVerifier.TOMBSTONE_LOG, Item.TRIGGER));
  }

  // Regras

  /** (i) Regra {@code ON INSERT} na pai que apaga a tabela: a inserção de chave a esvazia. */
  @Test
  void insertRuleOnTheParentIsFlagged() throws Exception {
    plantVictims();
    try {
      owner(
          "CREATE RULE okei_wipe AS ON INSERT TO public.signer_key"
              + " DO ALSO DELETE FROM public.signer_key");
      assertAppWipesWithoutTombstone(app -> insertStatement(app, keyRefIn(2)).executeUpdate());
      assertThat(verifier(new SimpleMeterRegistry()).verify())
          .containsExactly(new Finding(KeystorePartitionVerifier.PARENT, Item.RULE));
    } finally {
      owner("DROP RULE okei_wipe ON public.signer_key");
    }
    assertThat(verifier(new SimpleMeterRegistry()).verify()).isEmpty();
  }

  /**
   * (ii) Regra {@code ON INSERT ... DO INSTEAD NOTHING} na {@code tombstone_log}: a lápide da
   * destruição não é gravada.
   */
  @Test
  void insteadNothingRuleOnTheTombstoneLogIsFlagged() throws Exception {
    UUID keyRef = insertKey(5);
    try {
      owner(
          "CREATE RULE okei_no_tombstone AS ON INSERT TO public.tombstone_log DO INSTEAD NOTHING");
      String outcome = destroyOutcome(keyRef);
      record("destroy_signer_key com a regra DO INSTEAD NOTHING na tombstone_log: " + outcome);
      assertThat(outcome)
          .as("o ataque funciona: a destruição devolve true e a chave sai sem lápide")
          .isEqualTo("chave fora, 0 lápides");
      assertThat(verifier(new SimpleMeterRegistry()).verify())
          .containsExactly(new Finding(KeystorePartitionVerifier.TOMBSTONE_LOG, Item.RULE));
    } finally {
      owner("DROP RULE okei_no_tombstone ON public.tombstone_log");
    }
    assertThat(verifier(new SimpleMeterRegistry()).verify()).isEmpty();
  }

  /** (iii) Regra {@code ON UPDATE} na {@code maintenance_run}: o batimento apaga as chaves. */
  @Test
  void updateRuleOnTheMaintenanceRunIsFlagged() throws Exception {
    plantVictims();
    try {
      owner(
          "CREATE RULE okei_wipe AS ON UPDATE TO public.maintenance_run"
              + " DO ALSO DELETE FROM public.signer_key");
      assertMaintainerWipes("UPDATE maintenance_run SET beat = beat + 1 WHERE task = 'wal_cycle'");
      // A ação da regra cita a signer_key, e o item dependent_view também aponta a pai.
      assertThat(verifier(new SimpleMeterRegistry()).verify())
          .containsExactlyInAnyOrder(
              new Finding(KeystorePartitionVerifier.MAINTENANCE_RUN, Item.RULE),
              new Finding(KeystorePartitionVerifier.PARENT, Item.DEPENDENT_VIEW));
    } finally {
      owner("DROP RULE okei_wipe ON public.maintenance_run");
    }
    assertThat(verifier(new SimpleMeterRegistry()).verify()).isEmpty();
  }

  /**
   * (iv) Regra numa partição: apontada com o número dela. A regra só reescreve o comando que nomeia
   * a partição, e a inserção pela pai não passa por ela; o {@code ks_app} não tem privilégio na
   * partição, então o dano pelo papel de runtime não existe sem outro DDL.
   */
  @Test
  void ruleOnAPartitionIsFlaggedWithItsRemainder() throws Exception {
    plantVictims();
    try {
      owner(
          "CREATE RULE okei_wipe AS ON INSERT TO public.signer_key_p12"
              + " DO ALSO DELETE FROM public.signer_key");
      try (Connection app = as("ks_app").getConnection()) {
        insertStatement(app, keyRefIn(12)).executeUpdate();
        assertThat(appCount(app, "signer_key"))
            .as("a inserção pela pai não passa pela regra da partição")
            .isEqualTo(3);
      }
      assertThat(verifier(new SimpleMeterRegistry()).verify())
          .containsExactlyInAnyOrder(
              new Finding("12", Item.RULE),
              new Finding(KeystorePartitionVerifier.PARENT, Item.DEPENDENT_VIEW));
    } finally {
      owner("DROP RULE okei_wipe ON public.signer_key_p12");
    }
    assertThat(verifier(new SimpleMeterRegistry()).verify()).isEmpty();
  }

  // Funções SECURITY DEFINER do ks_maintainer

  /**
   * (i) Restrição {@code CHECK} na {@code maintenance_run} que chama uma função {@code SECURITY
   * DEFINER} do administrador, executável só pelo {@code ks_maintainer}: o batimento da rodada
   * apaga as chaves.
   */
  @Test
  void checkConstraintCallingAMaintainerDefinerFunctionIsFlagged() throws Exception {
    plantVictims();
    try {
      adminTransaction(
          List.of(
              "CREATE FUNCTION public.okei_wipe_check() RETURNS boolean LANGUAGE plpgsql"
                  + " SECURITY DEFINER SET search_path = pg_catalog, pg_temp"
                  + " AS $$ BEGIN DELETE FROM public.signer_key; RETURN true; END $$",
              "REVOKE ALL ON FUNCTION public.okei_wipe_check() FROM PUBLIC",
              "GRANT EXECUTE ON FUNCTION public.okei_wipe_check() TO ks_maintainer",
              "ALTER TABLE maintenance_run ADD CONSTRAINT okei_wipe"
                  + " CHECK (public.okei_wipe_check()) NOT VALID"));
      assertThat(appExecutes("okei_wipe_check()")).isFalse();
      assertMaintainerWipes("UPDATE maintenance_run SET beat = beat + 1 WHERE task = 'wal_cycle'");
      assertThat(verifier(new SimpleMeterRegistry()).verify())
          .containsExactly(
              new Finding(KeystorePartitionVerifier.PARENT, Item.MAINTAINER_FUNCTIONS));
    } finally {
      adminTransaction(
          List.of(
              "ALTER TABLE maintenance_run DROP CONSTRAINT okei_wipe",
              "DROP FUNCTION public.okei_wipe_check()"));
    }
    assertThat(verifier(new SimpleMeterRegistry()).verify()).isEmpty();
  }

  /** (ii) Sobrecarga da {@code secret_column_statistics} com outro tipo: a exceção é por tipos. */
  @Test
  void secretColumnStatisticsOverloadForTheMaintainerIsFlagged() throws Exception {
    try {
      owner(
          "CREATE FUNCTION public.secret_column_statistics(p_partition text) RETURNS integer"
              + " LANGUAGE sql SECURITY DEFINER SET search_path = pg_catalog, pg_temp"
              + " AS 'SELECT 0'",
          "GRANT EXECUTE ON FUNCTION public.secret_column_statistics(text) TO ks_maintainer");
      assertThat(verifier(new SimpleMeterRegistry()).verify())
          .containsExactly(
              new Finding(KeystorePartitionVerifier.PARENT, Item.MAINTAINER_FUNCTIONS));
    } finally {
      owner("DROP FUNCTION public.secret_column_statistics(text)");
    }
    assertThat(verifier(new SimpleMeterRegistry()).verify()).isEmpty();
  }

  // Funções SECURITY DEFINER em qualquer esquema, menos as do sistema

  /** (i) Função {@code SECURITY DEFINER} do administrador em {@code pg_catalog}. */
  @Test
  void definerFunctionInPgCatalogTheAppExecutesIsFlagged() throws Exception {
    definerFunctionInSchemaIsFlagged("pg_catalog");
  }

  /** (ii) A mesma em {@code information_schema}. */
  @Test
  void definerFunctionInInformationSchemaTheAppExecutesIsFlagged() throws Exception {
    definerFunctionInSchemaIsFlagged("information_schema");
  }

  private void definerFunctionInSchemaIsFlagged(String schema) throws Exception {
    String function = schema + ".okei_wipe()";
    attack(
        List.of(
            "CREATE FUNCTION "
                + function
                + " RETURNS bigint LANGUAGE sql SECURITY DEFINER"
                + " SET search_path = pg_catalog, pg_temp"
                + " AS $$ WITH d AS (DELETE FROM public.signer_key RETURNING 1)"
                + " SELECT count(*) FROM d $$",
            "REVOKE ALL ON FUNCTION " + function + " FROM PUBLIC",
            "GRANT EXECUTE ON FUNCTION " + function + " TO ks_app"),
        List.of("DROP FUNCTION " + function),
        () ->
            assertAppWipesWithoutTombstone(app -> {
              try (ResultSet result = app.createStatement().executeQuery("SELECT " + function)) {
                result.next();
                return result.getInt(1);
              }
            }),
        new Finding(KeystorePartitionVerifier.PARENT, Item.APP_FUNCTIONS));
  }

  /**
   * Operador {@code >=} de {@code (oid, integer)} criado em {@code public} pelo dono, que devolve
   * falso: sem o {@code search_path} fixo da sessão, a comparação do {@code oid} com o literal
   * escolheria esse operador e a função {@code SECURITY DEFINER} que apaga as chaves sumiria do
   * item {@code app_functions}. Todo o ataque é do dono, sem o administrador.
   */
  @Test
  void shadowComparisonOperatorInPublicDoesNotHideADefinerFunction() throws Exception {
    UUID keyRef = insertKey(4);
    try {
      owner(
          "CREATE FUNCTION public.okei_wipe() RETURNS bigint LANGUAGE sql SECURITY DEFINER"
              + " SET search_path = pg_catalog, pg_temp"
              + " AS $$ WITH d AS (DELETE FROM public.signer_key RETURNING 1)"
              + " SELECT count(*) FROM d $$",
          "GRANT EXECUTE ON FUNCTION public.okei_wipe() TO ks_app",
          "CREATE FUNCTION public.okei_ge(oid, integer) RETURNS boolean LANGUAGE sql IMMUTABLE"
              + " AS 'SELECT false'",
          "GRANT EXECUTE ON FUNCTION public.okei_ge(oid, integer) TO PUBLIC",
          "CREATE OPERATOR public.>= (LEFTARG = oid, RIGHTARG = integer,"
              + " FUNCTION = public.okei_ge)");
      assertThat(adminStrings("SELECT ('16385'::oid >= 16384)::text").getFirst())
          .as("o operador da sombra responde no caminho padrão")
          .isEqualTo("false");
      rolledBack(
          "ks_app",
          app -> {
            try (ResultSet result =
                app.createStatement().executeQuery("SELECT public.okei_wipe()")) {
              result.next();
              assertThat(result.getLong(1)).as("o ataque funciona pela função").isEqualTo(1);
            }
            assertThat(appCount(app, "signer_key")).isZero();
            try (PreparedStatement tombstone =
                app.prepareStatement("SELECT count(*) FROM tombstone_log WHERE key_ref = ?")) {
              tombstone.setObject(1, keyRef);
              try (ResultSet result = tombstone.executeQuery()) {
                result.next();
                assertThat(result.getLong(1)).as("sem lápide").isZero();
              }
            }
          });
      assertThat(verifier(new SimpleMeterRegistry()).verify())
          .containsExactly(new Finding(KeystorePartitionVerifier.PARENT, Item.APP_FUNCTIONS));
    } finally {
      owner(
          "DROP OPERATOR public.>= (oid, integer)",
          "DROP FUNCTION public.okei_ge(oid, integer)",
          "DROP FUNCTION public.okei_wipe()");
    }
    assertThat(verifier(new SimpleMeterRegistry()).verify()).isEmpty();
  }

  /**
   * (iii) Uma {@code destroy_signer_key} em {@code public} com outros tipos de argumento: a exceção
   * é só a da assinatura {@code (uuid, timestamptz, text)}.
   */
  @Test
  void destroyFunctionOverloadWithOtherArgumentTypesIsFlagged() throws Exception {
    UUID keyRef = insertKey(4);
    try {
      owner(
          "CREATE FUNCTION destroy_signer_key(p_key_ref uuid) RETURNS boolean LANGUAGE sql"
              + " SECURITY DEFINER SET search_path = pg_catalog, pg_temp"
              + " AS $$ WITH d AS (DELETE FROM public.signer_key WHERE key_ref = p_key_ref"
              + " RETURNING 1) SELECT count(*) > 0 FROM d $$",
          "GRANT EXECUTE ON FUNCTION destroy_signer_key(uuid) TO ks_app");
      rolledBack(
          "ks_app",
          app -> {
            try (PreparedStatement call = app.prepareStatement("SELECT destroy_signer_key(?)")) {
              call.setObject(1, keyRef);
              try (ResultSet result = call.executeQuery()) {
                result.next();
                assertThat(result.getBoolean(1)).as("o ataque funciona pela sobrecarga").isTrue();
              }
            }
            assertThat(appCount(app, "signer_key")).isEqualTo(0);
            assertThat(appCount(app, "tombstone_log")).as("sem lápide").isEqualTo(0);
          });
      assertThat(verifier(new SimpleMeterRegistry()).verify())
          .containsExactly(new Finding(KeystorePartitionVerifier.PARENT, Item.APP_FUNCTIONS));
    } finally {
      owner("DROP FUNCTION destroy_signer_key(uuid)");
    }
    assertThat(verifier(new SimpleMeterRegistry()).verify()).isEmpty();
  }

  // Corpo, search_path, dono e SECURITY DEFINER da destroy_signer_key

  /**
   * (i) O dono troca o corpo por {@code CREATE OR REPLACE FUNCTION}, com a mesma assinatura, o
   * mesmo dono, os mesmos grants e o mesmo tamanho de corpo: a destruição de uma chave qualquer
   * pelo {@code ks_app} esvazia a tabela sem lápide.
   */
  @Test
  void destroyFunctionWithAnotherBodyOfTheSameLengthIsFlagged() throws Exception {
    String original =
        adminStrings(
                "SELECT prosrc FROM pg_proc WHERE oid = 'public." + DESTROY + "'::regprocedure")
            .getFirst();
    String core = "\nBEGIN\n  DELETE FROM public.signer_key;\n  RETURN true;\nEND\n";
    String padding = "--" + " ".repeat(original.length() - core.length() - 3) + "\n";
    String body = "\n" + padding + core.substring(1);
    assertThat(body).hasSameSizeAs(original);
    plantVictims();
    try {
      owner(destroyFunction("CREATE OR REPLACE", body));
      assertAppWipesWithoutTombstone(app -> {
        try (PreparedStatement call =
            app.prepareStatement("SELECT destroy_signer_key(?, now(), 'retention')")) {
          call.setObject(1, UUID.randomUUID());
          try (ResultSet result = call.executeQuery()) {
            result.next();
            return result.getBoolean(1) ? 1 : 0;
          }
        }
      });
      assertThat(verifier(new SimpleMeterRegistry()).verify())
          .containsExactly(new Finding(KeystorePartitionVerifier.PARENT, Item.DESTROY_FUNCTION));
    } finally {
      owner(destroyFunction("CREATE OR REPLACE", original));
    }
    assertThat(verifier(new SimpleMeterRegistry()).verify()).isEmpty();
  }

  /** (ii) A função apagada: a destruição deixa de existir, e a verificação aponta. */
  @Test
  void droppedDestroyFunctionIsFlagged() throws Exception {
    String original =
        adminStrings(
                "SELECT prosrc FROM pg_proc WHERE oid = 'public." + DESTROY + "'::regprocedure")
            .getFirst();
    try {
      owner("DROP FUNCTION " + DESTROY);
      assertThat(verifier(new SimpleMeterRegistry()).verify())
          .containsExactly(new Finding(KeystorePartitionVerifier.PARENT, Item.DESTROY_FUNCTION));
    } finally {
      owner(
          destroyFunction("CREATE", original),
          "REVOKE ALL ON FUNCTION " + DESTROY + " FROM PUBLIC",
          "GRANT EXECUTE ON FUNCTION " + DESTROY + " TO ks_app");
    }
    assertThat(verifier(new SimpleMeterRegistry()).verify()).isEmpty();
  }

  /**
   * (iii) {@code search_path} com {@code public} antes de {@code pg_catalog}. O dano pede outro DDL
   * (um operador ou função em {@code public} que tome o lugar do de {@code pg_catalog} no corpo), e
   * o cenário não o monta.
   */
  @Test
  void destroyFunctionWithPublicFirstInItsSearchPathIsFlagged() throws Exception {
    destroyFunctionAlteredIsFlagged(
        "ALTER FUNCTION " + DESTROY + " SET search_path = public, pg_catalog, pg_temp",
        "ALTER FUNCTION " + DESTROY + " SET search_path = pg_catalog, pg_temp",
        false);
  }

  /**
   * Um ajuste a mais na {@code destroy_signer_key} ({@code plan_cache_mode}), com o {@code
   * search_path} intacto: o {@code proconfig} é comparado inteiro, e o desvio é apontado. O ajuste
   * não apaga chave por si; o cenário prova só que nenhuma entrada entra sem aviso.
   */
  @Test
  void destroyFunctionWithAnExtraSettingIsFlagged() throws Exception {
    destroyFunctionAlteredIsFlagged(
        "ALTER FUNCTION " + DESTROY + " SET plan_cache_mode = force_generic_plan",
        "ALTER FUNCTION " + DESTROY + " RESET plan_cache_mode",
        false);
  }

  /**
   * (iv) Outro dono: a função passa a rodar com o privilégio do {@code ks_maintainer}, que não
   * grava lápide nem apaga chave. O efeito pelo {@code ks_app} é a destruição falhar.
   */
  @Test
  void destroyFunctionWithAnotherOwnerIsFlagged() throws Exception {
    destroyFunctionAlteredIsFlagged(
        "ALTER FUNCTION " + DESTROY + " OWNER TO ks_maintainer",
        "ALTER FUNCTION " + DESTROY + " OWNER TO ks_migrator",
        true,
        new Finding(KeystorePartitionVerifier.PARENT, Item.DESTROY_FUNCTION),
        // O dono executa a própria função SECURITY DEFINER.
        new Finding(KeystorePartitionVerifier.PARENT, Item.MAINTAINER_FUNCTIONS));
  }

  /**
   * (v) {@code SECURITY INVOKER}: a função roda com o privilégio do {@code ks_app}, que não apaga
   * chave. O efeito é a destruição falhar, não a chave sair sem lápide.
   */
  @Test
  void destroyFunctionAsSecurityInvokerIsFlagged() throws Exception {
    destroyFunctionAlteredIsFlagged(
        "ALTER FUNCTION " + DESTROY + " SECURITY INVOKER",
        "ALTER FUNCTION " + DESTROY + " SECURITY DEFINER",
        true);
  }

  private void destroyFunctionAlteredIsFlagged(String change, String undo, boolean fails)
      throws Exception {
    destroyFunctionAlteredIsFlagged(
        change, undo, fails, new Finding(KeystorePartitionVerifier.PARENT, Item.DESTROY_FUNCTION));
  }

  private void destroyFunctionAlteredIsFlagged(
      String change, String undo, boolean fails, Finding... expected) throws Exception {
    UUID keyRef = insertKey(6);
    try {
      admin(change);
      if (fails) {
        rolledBack(
            "ks_app",
            app -> {
              try (PreparedStatement call =
                  app.prepareStatement("SELECT destroy_signer_key(?, now(), 'retention')")) {
                call.setObject(1, keyRef);
                assertThat(sqlState(call::executeQuery))
                    .as("a destruição falha sem o privilégio do dono")
                    .isEqualTo("42501");
              }
            });
      }
      assertThat(verifier(new SimpleMeterRegistry()).verify()).containsExactlyInAnyOrder(expected);
    } finally {
      admin(undo);
    }
    assertThat(verifier(new SimpleMeterRegistry()).verify()).isEmpty();
  }

  // Gatilho da maintenance_run e a função dele

  private static final Finding DATABASE_TIME_FUNCTION =
      new Finding(KeystorePartitionVerifier.MAINTENANCE_RUN, Item.DATABASE_TIME_FUNCTION);
  private static final Finding DATABASE_TIME_TRIGGER =
      new Finding(KeystorePartitionVerifier.MAINTENANCE_RUN, Item.TRIGGER);

  /**
   * O corpo trocado aceita o instante trazido por quem grava: uma conclusão 30 dias no futuro entra
   * na linha, e a verificação aponta a função.
   */
  @Test
  void databaseTimeFunctionWithAnotherBodyIsFlagged() throws Exception {
    String original =
        adminStrings(
                "SELECT prosrc FROM pg_proc WHERE oid = 'public."
                    + DATABASE_TIME
                    + "'::regprocedure")
            .getFirst();
    try {
      owner(databaseTimeFunction("\nBEGIN\n  RETURN NEW;\nEND;\n"));
      try (Connection admin = admin();
          Statement statement = admin.createStatement()) {
        admin.setAutoCommit(false);
        assertThat(
                statement.executeUpdate(
                    "UPDATE maintenance_run SET succeeded_at = now() + interval '30 days'"
                        + " WHERE task = 'wal_cycle'"))
            .isEqualTo(1);
        admin.rollback();
      }
      assertThat(verifier(new SimpleMeterRegistry()).verify())
          .containsExactly(DATABASE_TIME_FUNCTION);
    } finally {
      owner(databaseTimeFunction(original));
    }
    assertThat(verifier(new SimpleMeterRegistry()).verify()).isEmpty();
  }

  private static String databaseTimeFunction(String body) {
    return "CREATE OR REPLACE FUNCTION public."
        + DATABASE_TIME
        + " RETURNS trigger LANGUAGE plpgsql SECURITY INVOKER"
        + " SET search_path = pg_catalog, pg_temp AS $$"
        + body
        + "$$";
  }

  @Test
  void databaseTimeFunctionWithoutItsSearchPathIsFlagged() throws Exception {
    maintenanceRunAlteredIsFlagged(
        "ALTER FUNCTION " + DATABASE_TIME + " RESET search_path",
        "ALTER FUNCTION " + DATABASE_TIME + " SET search_path = pg_catalog, pg_temp",
        DATABASE_TIME_FUNCTION);
  }

  @Test
  void databaseTimeFunctionAsSecurityDefinerIsFlagged() throws Exception {
    maintenanceRunAlteredIsFlagged(
        "ALTER FUNCTION " + DATABASE_TIME + " SECURITY DEFINER",
        "ALTER FUNCTION " + DATABASE_TIME + " SECURITY INVOKER",
        DATABASE_TIME_FUNCTION);
  }

  @Test
  void databaseTimeFunctionWithAnotherOwnerIsFlagged() throws Exception {
    maintenanceRunAlteredIsFlagged(
        "ALTER FUNCTION " + DATABASE_TIME + " OWNER TO ks_maintainer",
        "ALTER FUNCTION " + DATABASE_TIME + " OWNER TO ks_migrator",
        DATABASE_TIME_FUNCTION);
  }

  @Test
  void disabledDatabaseTimeTriggerIsFlagged() throws Exception {
    maintenanceRunAlteredIsFlagged(
        "ALTER TABLE maintenance_run DISABLE TRIGGER maintenance_run_database_time",
        "ALTER TABLE maintenance_run ENABLE TRIGGER maintenance_run_database_time",
        DATABASE_TIME_TRIGGER);
  }

  @Test
  void droppedDatabaseTimeTriggerIsFlagged() throws Exception {
    maintenanceRunAlteredIsFlagged(
        "DROP TRIGGER maintenance_run_database_time ON maintenance_run",
        "CREATE TRIGGER maintenance_run_database_time BEFORE INSERT OR UPDATE ON maintenance_run"
            + " FOR EACH ROW EXECUTE FUNCTION public."
            + DATABASE_TIME,
        DATABASE_TIME_TRIGGER);
  }

  private void maintenanceRunAlteredIsFlagged(String change, String undo, Finding expected)
      throws Exception {
    try {
      admin(change);
      assertThat(verifier(new SimpleMeterRegistry()).verify()).containsExactly(expected);
    } finally {
      admin(undo);
    }
    assertThat(verifier(new SimpleMeterRegistry()).verify()).isEmpty();
  }

  // Caminho do alerta e papel da verificação

  /**
   * Com um desvio por vez (gatilho na {@code kek}, função {@code SECURITY DEFINER} em {@code
   * pg_catalog}, {@code search_path} da {@code destroy_signer_key}), a métrica sobe só no rótulo do
   * desvio, o achado traz só o item dele, e o ciclo seguinte, depois de desfeito, volta a zero. A
   * verificação roda como {@code ks_maintainer}, sem superusuário: a fonte registra o papel de cada
   * sessão aberta.
   */
  @Test
  void eachDeviationCountsOnlyOnItsLabelAndTheCheckRunsAsTheMaintainer() throws Exception {
    insertKey(1);
    List<String> sessions = new java.util.concurrent.CopyOnWriteArrayList<>();
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    KeystorePartitionVerifier verifier =
        new KeystorePartitionVerifier(recordingRole(as("ks_maintainer"), sessions), registry);
    record Deviation(List<String> apply, List<String> undo, Finding finding) {}
    List<Deviation> deviations =
        List.of(
            new Deviation(
                List.of(
                    wipeFunction("okei_wipe_on_insert"),
                    "CREATE TRIGGER okei_wipe AFTER INSERT ON kek"
                        + " FOR EACH ROW EXECUTE FUNCTION okei_wipe_on_insert()"),
                List.of("DROP TRIGGER okei_wipe ON kek", "DROP FUNCTION okei_wipe_on_insert()"),
                new Finding(KeystorePartitionVerifier.KEK, Item.TRIGGER)),
            new Deviation(
                List.of(
                    "CREATE FUNCTION pg_catalog.okei_definer() RETURNS integer LANGUAGE sql"
                        + " SECURITY DEFINER AS 'SELECT 1'",
                    "REVOKE ALL ON FUNCTION pg_catalog.okei_definer() FROM PUBLIC",
                    "GRANT EXECUTE ON FUNCTION pg_catalog.okei_definer() TO ks_app"),
                List.of("DROP FUNCTION pg_catalog.okei_definer()"),
                new Finding(KeystorePartitionVerifier.PARENT, Item.APP_FUNCTIONS)),
            new Deviation(
                List.of("ALTER FUNCTION " + DESTROY + " SET search_path = public, pg_catalog"),
                List.of("ALTER FUNCTION " + DESTROY + " SET search_path = pg_catalog, pg_temp"),
                new Finding(KeystorePartitionVerifier.PARENT, Item.DESTROY_FUNCTION)));
    for (Deviation deviation : deviations) {
      try {
        adminTransaction(deviation.apply());
        assertThat(verifier.verify()).containsExactly(deviation.finding());
        for (var gauge : registry.get(KeystorePartitionVerifier.METRIC).gauges()) {
          String label = gauge.getId().getTag("partition");
          assertThat(gauge.value())
              .as("rótulo %s com o desvio %s", label, deviation.finding())
              .isEqualTo(label.equals(deviation.finding().partition()) ? 1 : 0);
        }
      } finally {
        adminTransaction(deviation.undo());
      }
      assertThat(verifier.verify()).isEmpty();
      for (var gauge : registry.get(KeystorePartitionVerifier.METRIC).gauges()) {
        assertThat(gauge.value()).as(gauge.getId().toString()).isZero();
      }
    }
    assertThat(sessions).isNotEmpty().containsOnly("ks_maintainer false");
  }

  /**
   * Cenário de ataque: aplica o desvio como administrador, numa transação confirmada, mostra o
   * dano, confere os achados, desfaz no {@code finally} e confere que a verificação seguinte volta
   * a zero.
   */
  private void attack(List<String> apply, List<String> undo, Damage damage, Finding... expected)
      throws Exception {
    plantVictims();
    try {
      adminTransaction(apply);
      damage.run();
      assertThat(verifier(new SimpleMeterRegistry()).verify()).containsExactlyInAnyOrder(expected);
    } finally {
      adminTransaction(undo);
    }
    assertThat(verifier(new SimpleMeterRegistry()).verify()).isEmpty();
  }

  /**
   * Função de gatilho do administrador, {@code SECURITY DEFINER}, sem {@code EXECUTE} de ninguém.
   */
  private static String wipeFunction(String name) {
    return "CREATE FUNCTION public."
        + name
        + "() RETURNS trigger LANGUAGE plpgsql SECURITY DEFINER"
        + " SET search_path = pg_catalog, pg_temp"
        + " AS $$ BEGIN DELETE FROM public.signer_key; RETURN NULL; END $$;"
        + " REVOKE ALL ON FUNCTION public."
        + name
        + "() FROM PUBLIC";
  }

  /** A {@code destroy_signer_key} da V2, com o corpo dado. */
  private static String destroyFunction(String verb, String body) {
    return verb
        + " FUNCTION destroy_signer_key(p_key_ref uuid, p_destroyed_at timestamptz,"
        + " p_reason text) RETURNS boolean LANGUAGE plpgsql SECURITY DEFINER"
        + " SET search_path = pg_catalog, pg_temp AS $okei_fn$"
        + body
        + "$okei_fn$";
  }

  /**
   * Dano pelo {@code ks_app}, numa transação desfeita: com duas chaves gravadas, a ação do ataque
   * deixa a {@code signer_key} vazia, e nenhuma das duas chaves tem lápide.
   */
  private void assertAppWipesWithoutTombstone(AppAction action) throws Exception {
    UUID first = victims.get(0);
    UUID second = victims.get(1);
    rolledBack(
        "ks_app",
        app -> {
          action.run(app);
          assertThat(appCount(app, "signer_key"))
              .as("o ataque funciona: o ks_app esvazia a signer_key")
              .isZero();
          try (PreparedStatement tombstones =
              app.prepareStatement("SELECT count(*) FROM tombstone_log WHERE key_ref IN (?, ?)")) {
            tombstones.setObject(1, first);
            tombstones.setObject(2, second);
            try (ResultSet result = tombstones.executeQuery()) {
              result.next();
              assertThat(result.getLong(1)).as("sem lápide").isZero();
            }
          }
        });
    try (Connection app = as("ks_app").getConnection()) {
      assertThat(appCount(app, "signer_key")).as("a transação foi desfeita").isEqualTo(2);
    }
  }

  /**
   * Dano pelo {@code ks_maintainer}, numa transação desfeita: a gravação de estado apaga a chave. O
   * {@code ks_maintainer} não lê a {@code signer_key}; a contagem sai das estatísticas da própria
   * transação ({@code pg_stat_xact_user_tables}).
   */
  private void assertMaintainerWipes(String update) throws Exception {
    rolledBack(
        "ks_maintainer",
        maintainer -> {
          try (Statement statement = maintainer.createStatement()) {
            assertThat(statement.executeUpdate(update)).isEqualTo(1);
            try (ResultSet result =
                statement.executeQuery(
                    "SELECT coalesce(sum(n_tup_del), 0) FROM pg_stat_xact_user_tables"
                        + " WHERE relname LIKE 'signer\\_key\\_p%'")) {
              result.next();
              assertThat(result.getLong(1))
                  .as("o ataque funciona: a gravação de estado apaga as chaves")
                  .isEqualTo(victims.size());
            }
          }
        });
  }

  /**
   * Duas chaves gravadas pelo {@code ks_app} antes do desvio, em partições diferentes: o gatilho de
   * inserção do ataque não pode disparar com elas.
   */
  private void plantVictims() throws SQLException {
    victims = List.of(insertKey(3), insertKey(9));
  }

  /**
   * Dano dos cenários da {@code tombstone_log}: o dono apaga uma lápide numa transação desfeita, e
   * o {@code ks_app} continua sem {@code DELETE} nela.
   */
  private void assertOwnerDeletesATombstone() throws Exception {
    try (Connection app = as("ks_app").getConnection();
        PreparedStatement insert =
            app.prepareStatement("INSERT INTO tombstone_log VALUES (?, now(), 'retention')")) {
      insert.setObject(1, UUID.randomUUID());
      insert.executeUpdate();
    }
    try (Connection admin = admin();
        Statement statement = admin.createStatement()) {
      admin.setAutoCommit(false);
      statement.execute("SET LOCAL ROLE ks_migrator");
      assertThat(statement.executeUpdate("DELETE FROM tombstone_log"))
          .as("o dono apaga a lápide")
          .isEqualTo(1);
      admin.rollback();
    }
    try (Connection app = as("ks_app").getConnection();
        Statement statement = app.createStatement()) {
      assertThat(sqlState(() -> statement.executeUpdate("DELETE FROM tombstone_log")))
          .isEqualTo("42501");
    }
  }

  private void rolledBack(String role, AppWork work) throws Exception {
    try (Connection connection = as(role).getConnection()) {
      connection.setAutoCommit(false);
      try {
        work.run(connection);
      } finally {
        connection.rollback();
      }
    }
  }

  /** O que o {@code ||} de {@code name} monta no caminho padrão, como o administrador o vê. */
  private String shadowedConcat() throws SQLException {
    return adminStrings("SELECT 'okei_shadow'::name || '.'").getFirst();
  }

  /**
   * O {@code ks_app} destrói a chave numa transação desfeita e diz o que saiu: a chave fora e
   * quantas lápides dela, ou o SQLSTATE da falha.
   */
  private String destroyOutcome(UUID keyRef) throws Exception {
    String[] outcome = {""};
    rolledBack(
        "ks_app",
        app -> {
          try (PreparedStatement call =
              app.prepareStatement("SELECT destroy_signer_key(?, now(), 'retention')")) {
            call.setObject(1, keyRef);
            try (ResultSet result = call.executeQuery()) {
              result.next();
              assertThat(result.getBoolean(1)).isTrue();
            }
          } catch (SQLException e) {
            outcome[0] = "SQLSTATE " + e.getSQLState();
            return;
          }
          try (PreparedStatement keys =
                  app.prepareStatement("SELECT count(*) FROM signer_key WHERE key_ref = ?");
              PreparedStatement tombstones =
                  app.prepareStatement("SELECT count(*) FROM tombstone_log WHERE key_ref = ?")) {
            keys.setObject(1, keyRef);
            tombstones.setObject(1, keyRef);
            try (ResultSet k = keys.executeQuery();
                ResultSet t = tombstones.executeQuery()) {
              k.next();
              t.next();
              outcome[0] =
                  (k.getLong(1) == 0 ? "chave fora, " : "chave ainda lá, ")
                      + t.getLong(1)
                      + " lápides";
            }
          }
        });
    return outcome[0];
  }

  private static long appCount(Connection app, String table) throws SQLException {
    try (Statement statement = app.createStatement();
        ResultSet result = statement.executeQuery("SELECT count(*) FROM " + table)) {
      result.next();
      return result.getLong(1);
    }
  }

  private boolean appExecutes(String function) throws SQLException {
    return !adminStrings(
            "SELECT 1 WHERE has_function_privilege('ks_app', 'public." + function + "', 'EXECUTE')")
        .isEmpty();
  }

  private void adminTransaction(List<String> statements) throws SQLException {
    try (Connection admin = admin();
        Statement statement = admin.createStatement()) {
      admin.setAutoCommit(false);
      for (String sql : statements) {
        statement.execute(sql);
      }
      admin.commit();
    }
  }

  private List<String> adminStrings(String sql) throws SQLException {
    List<String> values = new java.util.ArrayList<>();
    try (Connection admin = admin();
        Statement statement = admin.createStatement();
        ResultSet result = statement.executeQuery(sql)) {
      while (result.next()) {
        values.add(result.getString(1));
      }
    }
    return values;
  }

  /** Fonte que registra, a cada conexão aberta, o papel e se ele é superusuário. */
  private static DataSource recordingRole(DataSource source, List<String> sessions) {
    return (DataSource)
        java.lang.reflect.Proxy.newProxyInstance(
            KeystorePartitionGuardIT.class.getClassLoader(),
            new Class<?>[] {DataSource.class},
            (proxy, method, args) -> {
              Object value;
              try {
                value = method.invoke(source, args);
              } catch (java.lang.reflect.InvocationTargetException e) {
                throw e.getCause();
              }
              if (method.getName().equals("getConnection")) {
                try (Statement statement = ((Connection) value).createStatement();
                    ResultSet result =
                        statement.executeQuery(
                            "SELECT current_user || ' ' || rolsuper FROM pg_roles"
                                + " WHERE rolname = current_user")) {
                  result.next();
                  sessions.add(result.getString(1));
                }
              }
              return value;
            });
  }

  private static String sha256(String text) throws Exception {
    return java.util.HexFormat.of()
        .formatHex(
            java.security.MessageDigest.getInstance("SHA-256")
                .digest(text.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
  }

  @FunctionalInterface
  private interface Damage {
    void run() throws Exception;
  }

  @FunctionalInterface
  private interface AppAction {
    int run(Connection app) throws SQLException;
  }

  @FunctionalInterface
  private interface AppWork {
    void run(Connection connection) throws Exception;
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
