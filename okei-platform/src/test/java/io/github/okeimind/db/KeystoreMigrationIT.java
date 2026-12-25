package io.github.okeimind.db;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Esquema, papéis e separação do keystore, com o banco principal e o keystore em duas instâncias
 * {@code postgres:18}. As listas esperadas (colunas, grants, papéis) ficam fixas neste teste e
 * nunca são lidas da migração.
 */
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class KeystoreMigrationIT {

  @Container private static final PostgreSQLContainer KEYSTORE = KeystorePostgres.newContainer();

  @Container private static final PostgreSQLContainer MAIN = MigratedPostgres.newContainer();

  private static KeystorePostgres keystore;
  private static MigratedPostgres main;

  /** Partições da signer_key, do resto 0 ao 15. Lista fixa, nunca lida da migração. */
  private static final List<String> PARTITIONS =
      List.of(
          "signer_key_p00",
          "signer_key_p01",
          "signer_key_p02",
          "signer_key_p03",
          "signer_key_p04",
          "signer_key_p05",
          "signer_key_p06",
          "signer_key_p07",
          "signer_key_p08",
          "signer_key_p09",
          "signer_key_p10",
          "signer_key_p11",
          "signer_key_p12",
          "signer_key_p13",
          "signer_key_p14",
          "signer_key_p15");

  private static final List<String> SIGNER_KEY_COLUMNS =
      List.of(
          "key_ref uuid",
          "account_id uuid",
          "environment text",
          "wrapped_key bytea",
          "kek_version integer",
          "created_at timestamp with time zone");

  private static Map<String, List<String>> columns() {
    Map<String, List<String>> columns = new java.util.TreeMap<>(BASE_COLUMNS);
    PARTITIONS.forEach(partition -> columns.put(partition, SIGNER_KEY_COLUMNS));
    return Map.copyOf(columns);
  }

  private static final Map<String, List<String>> BASE_COLUMNS =
      Map.of(
          "kek",
          List.of(
              "version integer",
              "wrapped_data_key bytea",
              "created_at timestamp with time zone",
              "retired_at timestamp with time zone"),
          "signer_key",
          List.of(
              "key_ref uuid",
              "account_id uuid",
              "environment text",
              "wrapped_key bytea",
              "kek_version integer",
              "created_at timestamp with time zone"),
          "tombstone_log",
          List.of("key_ref uuid", "destroyed_at timestamp with time zone", "reason text"),
          "maintenance_run",
          List.of(
              "task text",
              "succeeded_at timestamp with time zone",
              "pending_since timestamp with time zone",
              "beat bigint",
              "requests bigint",
              "completions bigint"),
          "signer_key_rewrite",
          List.of(
              "partition_remainder smallint",
              "last_success_at timestamp with time zone",
              "last_attempt_at timestamp with time zone",
              "consecutive_failures integer",
              "last_error_code text"));

  /** Tabela, coluna e tipo, na ordem das colunas. Lista fixa. */
  private static final Map<String, List<String>> COLUMNS = columns();

  private static Set<String> grants() {
    Set<String> grants = new TreeSet<>(BASE_GRANTS);
    PARTITIONS.forEach(partition -> grants.add("ks_maintainer " + partition + " MAINTAIN"));
    return Set.copyOf(grants);
  }

  /** Grants por coluna de quem não é dono. Matriz fixa. */
  private static final Set<String> COLUMN_GRANTS =
      Set.of(
          "ks_maintainer maintenance_run.beat UPDATE",
          "ks_maintainer maintenance_run.completions UPDATE",
          "ks_maintainer maintenance_run.requests UPDATE",
          "ks_maintainer signer_key_rewrite.consecutive_failures UPDATE",
          "ks_maintainer signer_key_rewrite.last_attempt_at UPDATE",
          "ks_maintainer signer_key_rewrite.last_error_code UPDATE",
          "ks_maintainer signer_key_rewrite.last_success_at UPDATE");

  private static final Set<String> BASE_GRANTS =
      Set.of(
          "ks_app kek INSERT",
          "ks_app kek SELECT",
          "ks_app signer_key INSERT",
          "ks_app signer_key SELECT",
          "ks_app tombstone_log INSERT",
          "ks_app tombstone_log SELECT",
          "ks_maintainer maintenance_run SELECT",
          "ks_maintainer signer_key_rewrite SELECT");

  /**
   * Grants de quem não é dono, por tabela, na pai e em cada partição. Matriz fixa: o ks_app não tem
   * UPDATE em nada nem DELETE na signer_key, e nenhum grant em partição (a chave sai só pela função
   * de destruição; ele lê e grava pela pai); o ks_maintainer tem só MAINTAIN em cada partição, nada
   * na pai, e lê a signer_key_rewrite.
   */
  private static final Set<String> GRANTS = grants();

  /** Funções do keystore e quem as executa. Lista fixa. */
  private static final Set<String> FUNCTION_GRANTS =
      Set.of("destroy_signer_key ks_app EXECUTE", "secret_column_statistics ks_maintainer EXECUTE");

  /**
   * Colunas de material secreto do keystore, fora das estatísticas do planejador, na pai e em cada
   * partição. Lista fixa.
   */
  private static final Set<String> SECRET_COLUMNS = secretColumns();

  private static Set<String> secretColumns() {
    Set<String> columns = new TreeSet<>(Set.of("kek.wrapped_data_key", "signer_key.wrapped_key"));
    PARTITIONS.forEach(partition -> columns.add(partition + ".wrapped_key"));
    return Set.copyOf(columns);
  }

  private static final List<String> KEYSTORE_ROLES =
      List.of("ks_migrator", "ks_app", "ks_maintainer");

  private static final List<String> MAIN_ROLES =
      List.of(
          "app_migrator", "app_api", "app_worker", "app_seal", "app_validator", "app_bootstrap");

  /** As migrações sobre as quais os testes rodam; a cadeia de outro administrador troca aqui. */
  KeystorePostgres migrated(PostgreSQLContainer container) throws SQLException {
    return KeystorePostgres.migrate(container);
  }

  @BeforeAll
  void migrate() throws SQLException {
    keystore = migrated(KEYSTORE);
    main = MigratedPostgres.migrate(MAIN);
  }

  // Esquema

  @Test
  void keystoreHasExactlyTheThreeTablesWithTheFixedColumnsAndNoPersonalData() throws Exception {
    Map<String, List<String>> columns = new LinkedHashMap<>();
    try (Connection admin = keystore.admin();
        Statement statement = admin.createStatement();
        ResultSet result =
            statement.executeQuery(
                "SELECT table_name, column_name, data_type FROM information_schema.columns"
                    + " WHERE table_schema = 'public' AND table_name <> 'flyway_schema_history'"
                    + " ORDER BY table_name, ordinal_position")) {
      while (result.next()) {
        columns
            .computeIfAbsent(result.getString(1), table -> new ArrayList<>())
            .add(result.getString(2) + " " + result.getString(3));
      }
    }

    assertThat(columns).isEqualTo(COLUMNS);
  }

  @Test
  void signerKeyAcceptsOnlyTheTwoTenantEnvironmentsAndSixtyByteWrappedKeys() throws Exception {
    try (Connection app = keystore.app()) {
      insertKek(app, 1);
      UUID account = UUID.randomUUID();
      insertSignerKey(app, UUID.randomUUID(), account, "production", new byte[60]);
      insertSignerKey(app, UUID.randomUUID(), account, "sandbox", new byte[60]);

      assertThat(
              sqlState(
                  () -> insertSignerKey(app, UUID.randomUUID(), account, "local", new byte[60])))
          .isEqualTo("23514");
      assertThat(
              sqlState(() ->
                  insertSignerKey(app, UUID.randomUUID(), account, "production", new byte[59])))
          .isEqualTo("23514");
      assertThat(
              sqlState(
                  () -> insertSignerKey(app, UUID.randomUUID(), account, "sandbox", new byte[61])))
          .isEqualTo("23514");
    }
  }

  // Papéis e grants

  @Test
  void grantsAreExactlyTheFixedMatrix() throws Exception {
    Set<String> grants = new TreeSet<>();
    try (Connection admin = keystore.admin();
        Statement statement = admin.createStatement();
        ResultSet result =
            statement.executeQuery(
                "SELECT grantee.rolname, c.relname, acl.privilege_type"
                    + " FROM pg_class c"
                    + " JOIN pg_namespace n ON n.oid = c.relnamespace AND n.nspname = 'public'"
                    + " CROSS JOIN LATERAL aclexplode(c.relacl) acl"
                    + " JOIN pg_roles grantee ON grantee.oid = acl.grantee"
                    + " WHERE c.relkind IN ('r', 'p', 'v', 'S') AND acl.grantee <> c.relowner")) {
      while (result.next()) {
        grants.add(result.getString(1) + " " + result.getString(2) + " " + result.getString(3));
      }
    }

    assertThat(grants).isEqualTo(GRANTS);
  }

  @Test
  void columnGrantsAreExactlyTheFixedMatrix() throws Exception {
    Set<String> grants = new TreeSet<>();
    try (Connection admin = keystore.admin();
        Statement statement = admin.createStatement();
        ResultSet result =
            statement.executeQuery(
                "SELECT grantee.rolname, c.relname || '.' || a.attname, acl.privilege_type"
                    + " FROM pg_attribute a"
                    + " JOIN pg_class c ON c.oid = a.attrelid"
                    + " JOIN pg_namespace n ON n.oid = c.relnamespace AND n.nspname = 'public'"
                    + " CROSS JOIN LATERAL aclexplode(a.attacl) acl"
                    + " JOIN pg_roles grantee ON grantee.oid = acl.grantee"
                    + " WHERE a.attacl IS NOT NULL AND acl.grantee <> c.relowner")) {
      while (result.next()) {
        grants.add(result.getString(1) + " " + result.getString(2) + " " + result.getString(3));
      }
    }

    assertThat(grants).isEqualTo(COLUMN_GRANTS);
  }

  @Test
  void tablesBelongToTheMigratorAndNoKeystoreRoleHasDangerousAttributes() throws Exception {
    try (Connection admin = keystore.admin();
        Statement statement = admin.createStatement()) {
      try (ResultSet owners =
          statement.executeQuery(
              "SELECT DISTINCT tableowner FROM pg_tables WHERE schemaname = 'public'"
                  + " AND tablename <> 'flyway_schema_history'")) {
        assertThat(owners.next()).isTrue();
        assertThat(owners.getString(1)).isEqualTo("ks_migrator");
        assertThat(owners.next()).isFalse();
      }
      for (String role : KEYSTORE_ROLES) {
        try (ResultSet attributes =
            statement.executeQuery(
                "SELECT rolcanlogin, rolsuper, rolbypassrls, rolcreaterole, rolcreatedb,"
                    + " rolreplication FROM pg_roles WHERE rolname = '"
                    + role
                    + "'")) {
          assertThat(attributes.next()).as(role).isTrue();
          assertThat(attributes.getBoolean(1)).as(role + " login").isTrue();
          for (int column = 2; column <= 6; column++) {
            assertThat(attributes.getBoolean(column)).as(role + " attribute " + column).isFalse();
          }
        }
      }
    }
  }

  @Test
  void runtimeRoleCannotUpdateKeysTouchTheKekOrCreateObjects() throws Exception {
    try (Connection app = keystore.app();
        Statement statement = app.createStatement()) {
      assertThat(sqlState(() -> statement.execute("UPDATE signer_key SET account_id = account_id")))
          .isEqualTo("42501");
      assertThat(sqlState(() -> statement.execute("UPDATE kek SET retired_at = now()")))
          .isEqualTo("42501");
      assertThat(sqlState(() -> statement.execute("DELETE FROM kek"))).isEqualTo("42501");
      assertThat(sqlState(() -> statement.execute("TRUNCATE signer_key"))).isEqualTo("42501");
      assertThat(sqlState(() -> statement.execute("CREATE TABLE stolen (k bytea)")))
          .isEqualTo("42501");
      assertThat(sqlState(() -> statement.execute("SELECT * FROM flyway_schema_history")))
          .isEqualTo("42501");
    }
  }

  /** Papel errado: um login do mesmo cluster sem grant não abre o banco nem lê as chaves. */
  @Test
  void anotherRoleOfTheClusterCannotConnectNorReadTheKeys() throws Exception {
    String password = KeystorePostgres.generatedPassword();
    keystore.executeAsAdmin("CREATE ROLE ks_probe LOGIN PASSWORD '" + password + "'");

    assertThatThrownBy(() -> DriverManager.getConnection(keystore.jdbcUrl(), "ks_probe", password))
        .isInstanceOf(SQLException.class)
        .extracting(e -> ((SQLException) e).getSQLState())
        .isEqualTo("42501");

    keystore.executeAsAdmin(
        "GRANT CONNECT ON DATABASE " + KeystorePostgres.DATABASE + " TO ks_probe");
    try (Connection probe = DriverManager.getConnection(keystore.jdbcUrl(), "ks_probe", password);
        Statement statement = probe.createStatement()) {
      for (String table : List.of("signer_key", "kek", "tombstone_log")) {
        assertThat(sqlState(() -> statement.executeQuery("SELECT * FROM " + table)))
            .as(table)
            .isEqualTo("42501");
      }
    } finally {
      keystore.executeAsAdmin(
          "REVOKE CONNECT ON DATABASE " + KeystorePostgres.DATABASE + " FROM ks_probe");
      keystore.executeAsAdmin("DROP ROLE ks_probe");
    }
  }

  // Destruição só pela função, e o papel da reescrita

  @Test
  void functionGrantsAreExactlyTheFixedListAndTheDestructionRunsAsTheOwner() throws Exception {
    Set<String> grants = new TreeSet<>();
    try (Connection admin = keystore.admin();
        Statement statement = admin.createStatement()) {
      try (ResultSet result =
          statement.executeQuery(
              "SELECT p.proname, grantee.rolname, acl.privilege_type"
                  + " FROM pg_proc p"
                  + " JOIN pg_namespace n ON n.oid = p.pronamespace AND n.nspname = 'public'"
                  + " CROSS JOIN LATERAL aclexplode(p.proacl) acl"
                  + " JOIN pg_roles grantee ON grantee.oid = acl.grantee"
                  + " WHERE acl.grantee <> p.proowner")) {
        while (result.next()) {
          grants.add(result.getString(1) + " " + result.getString(2) + " " + result.getString(3));
        }
      }
      try (ResultSet result =
          statement.executeQuery(
              "SELECT pg_get_userbyid(p.proowner), p.prosecdef, p.proconfig::text FROM pg_proc p"
                  + " WHERE p.proname = 'destroy_signer_key'")) {
        assertThat(result.next()).isTrue();
        assertThat(result.getString(1)).isEqualTo("ks_migrator");
        assertThat(result.getBoolean(2)).isTrue();
        assertThat(result.getString(3)).contains("search_path=pg_catalog, pg_temp");
      }
    }

    assertThat(grants).isEqualTo(FUNCTION_GRANTS);
  }

  /**
   * O ks_maintainer tem MAINTAIN em cada partição e nada na pai. O VACUUM FULL na pai, sem o
   * privilégio nela, só avisa que pula a pai e reescreve as partições uma a uma, cada uma na sua
   * transação; a reescrita usa o nome de cada partição para ter o resultado de cada uma.
   */
  @Test
  void maintainerHasOnlyMaintainOnEachPartitionOnAServerThatSupportsIt() throws Exception {
    try (Connection admin = keystore.admin();
        PreparedStatement statement =
            admin.prepareStatement(
                "SELECT has_table_privilege('ks_maintainer', ?, 'MAINTAIN'),"
                    + " has_table_privilege('ks_maintainer', ?,"
                    + " 'SELECT, INSERT, UPDATE, DELETE, TRUNCATE, REFERENCES, TRIGGER')")) {
      for (String partition : PARTITIONS) {
        statement.setString(1, partition);
        statement.setString(2, partition);
        try (ResultSet result = statement.executeQuery()) {
          result.next();
          assertThat(result.getBoolean(1)).as(partition + " MAINTAIN").isTrue();
          assertThat(result.getBoolean(2)).as(partition + " outros").isFalse();
        }
      }
    }
    try (Connection admin = keystore.admin();
        Statement statement = admin.createStatement();
        ResultSet result =
            statement.executeQuery(
                "SELECT current_setting('server_version_num')::int,"
                    + " NOT has_table_privilege('ks_maintainer', 'signer_key', 'MAINTAIN'),"
                    + " has_table_privilege('ks_maintainer', 'signer_key', 'SELECT'),"
                    + " has_table_privilege('ks_maintainer', 'tombstone_log', 'MAINTAIN'),"
                    + " has_table_privilege('ks_maintainer', 'kek', 'SELECT'),"
                    + " has_function_privilege('ks_maintainer',"
                    + " 'destroy_signer_key(uuid, timestamptz, text)', 'EXECUTE')")) {
      assertThat(result.next()).isTrue();
      assertThat(result.getInt(1)).isGreaterThanOrEqualTo(170000);
      assertThat(result.getBoolean(2)).isTrue();
      assertThat(result.getBoolean(3)).isFalse();
      assertThat(result.getBoolean(4)).isFalse();
      assertThat(result.getBoolean(5)).isFalse();
      assertThat(result.getBoolean(6)).isFalse();
    }
    try (Connection maintainer = keystore.connectAs("ks_maintainer");
        Statement statement = maintainer.createStatement()) {
      assertThat(sqlState(() -> statement.executeQuery("SELECT * FROM signer_key")))
          .isEqualTo("42501");
      assertThat(sqlState(() -> statement.execute("DELETE FROM signer_key"))).isEqualTo("42501");
      assertThat(sqlState(() -> statement.execute("VACUUM (FULL) public.signer_key_p03")))
          .isEqualTo("no error");
      assertThat(sqlState(() -> statement.execute("DELETE FROM signer_key_p03")))
          .isEqualTo("42501");
    }
  }

  @Test
  void destructionFunctionRefusesAnUnknownReasonAndKeepsTheFirstTombstone() throws Exception {
    UUID keyRef = UUID.randomUUID();
    try (Connection app = keystore.app();
        PreparedStatement destroy = app.prepareStatement("SELECT destroy_signer_key(?, ?, ?)")) {
      destroy.setObject(1, keyRef);
      destroy.setTimestamp(2, Timestamp.from(Instant.parse("2026-12-12T10:00:00Z")));
      destroy.setString(3, "unknown");
      assertThat(sqlState(destroy::executeQuery)).isEqualTo("22023");

      destroy.setString(3, "retention");
      destroy.executeQuery().close();
      destroy.setTimestamp(2, Timestamp.from(Instant.parse("2026-12-12T11:00:00Z")));
      destroy.setString(3, "controller");
      destroy.executeQuery().close();
    }
    try (Connection admin = keystore.admin();
        Statement statement = admin.createStatement();
        ResultSet result =
            statement.executeQuery(
                "SELECT destroyed_at, reason FROM tombstone_log WHERE key_ref = '"
                    + keyRef
                    + "'")) {
      assertThat(result.next()).isTrue();
      assertThat(result.getTimestamp(1).toInstant())
          .isEqualTo(Instant.parse("2026-12-12T10:00:00Z"));
      assertThat(result.getString(2)).isEqualTo("retention");
    }
  }

  // Colunas secretas fora das estatísticas do planejador

  @Test
  void secretColumnsHaveStatisticsTargetZeroAndEveryByteaColumnIsListed() throws Exception {
    Set<String> bytea = new TreeSet<>();
    Set<String> targetZero = new TreeSet<>();
    try (Connection admin = keystore.admin();
        Statement statement = admin.createStatement();
        ResultSet result =
            statement.executeQuery(
                "SELECT c.relname || '.' || a.attname, a.attstattarget = 0"
                    + " FROM pg_attribute a JOIN pg_class c ON c.oid = a.attrelid"
                    + " JOIN pg_namespace n ON n.oid = c.relnamespace AND n.nspname = 'public'"
                    + " WHERE c.relkind IN ('r', 'p') AND a.attnum > 0 AND NOT a.attisdropped"
                    + " AND a.atttypid = 'bytea'::regtype"
                    + " AND c.relname <> 'flyway_schema_history'")) {
      while (result.next()) {
        bytea.add(result.getString(1));
        if (result.getBoolean(2)) {
          targetZero.add(result.getString(1));
        }
      }
    }

    assertThat(bytea).isEqualTo(SECRET_COLUMNS);
    assertThat(targetZero).isEqualTo(SECRET_COLUMNS);
  }

  /**
   * Estatísticas do planejador com a tabela particionada: com 240 chaves nas 16 partições, o
   * autovacuum analisando cada partição, {@code ANALYZE} na pai e em cada partição, nenhuma linha
   * da {@code wrapped_key} em {@code pg_stats}, lida pelo ks_app e pelo administrador, na pai (com
   * {@code inherited} verdadeiro e falso) nem em partição nenhuma. A coluna de controle tem
   * estatística.
   */
  @Test
  void analyzeLeavesNoStatisticsRowForTheWrappedKeyOnTheParentNorOnAnyPartition() throws Exception {
    keystore.executeAsAdmin("ALTER SYSTEM SET autovacuum_naptime = '1s'");
    keystore.executeAsAdmin("ALTER SYSTEM SET autovacuum_analyze_threshold = 1");
    keystore.executeAsAdmin("ALTER SYSTEM SET autovacuum_analyze_scale_factor = 0");
    keystore.executeAsAdmin("SELECT pg_reload_conf()");
    try (Connection app = keystore.app()) {
      insertKek(app, 77);
      for (int i = 0; i < 240; i++) {
        insertSignerKey(
            app, UUID.randomUUID(), UUID.randomUUID(), "production", randomBytes(60), 77);
      }
    }
    awaitAutoanalyzeOfEveryPartition();
    keystore.executeAsAdmin("ANALYZE public.signer_key");
    for (String partition : PARTITIONS) {
      keystore.executeAsAdmin("ANALYZE public." + partition);
    }
    keystore.executeAsAdmin("ANALYZE public.kek");

    try (Connection admin = keystore.admin();
        Connection app = keystore.app()) {
      for (Connection reader : List.of(admin, app)) {
        assertThat(pgStats(reader, "signer_key", "wrapped_key", true)).isZero();
        assertThat(pgStats(reader, "signer_key", "wrapped_key", false)).isZero();
        for (String partition : PARTITIONS) {
          assertThat(pgStats(reader, partition, "wrapped_key", false)).as(partition).isZero();
        }
      }
      assertThat(secretStatisticsRows(admin)).isZero();
      assertThat(pgStats(admin, "signer_key", "key_ref", true)).as("controle na pai").isPositive();
      for (String partition : PARTITIONS) {
        assertThat(pgStats(admin, partition, "key_ref", false))
            .as("controle em " + partition)
            .isPositive();
      }
    }
    try (Connection maintainer = keystore.connectAs("ks_maintainer");
        Statement statement = maintainer.createStatement();
        ResultSet result = statement.executeQuery("SELECT public.secret_column_statistics()")) {
      result.next();
      assertThat(result.getInt(1)).isZero();
    }
  }

  /**
   * Catálogo: alvo de estatística 0 na wrapped_key da pai e de cada partição. Isca: uma partição
   * com alvo diferente de 0 aparece; controle: as 16 certas passam. A pai com alvo diferente de 0
   * grava a linha de herança mesmo com as partições em 0, e a partição criada depois não herda o
   * alvo.
   */
  @Test
  void statisticsTargetZeroHoldsOnTheParentAndOnEveryPartition() throws Exception {
    assertThat(relationsWithoutTargetZero()).isEmpty();

    keystore.executeAsAdmin(
        "ALTER TABLE signer_key_p05 ALTER COLUMN wrapped_key SET STATISTICS 100");
    try {
      assertThat(relationsWithoutTargetZero()).containsExactly("signer_key_p05");
    } finally {
      keystore.executeAsAdmin(
          "ALTER TABLE signer_key_p05 ALTER COLUMN wrapped_key SET STATISTICS 0");
    }
    assertThat(relationsWithoutTargetZero()).isEmpty();
  }

  private static List<String> relationsWithoutTargetZero() throws SQLException {
    List<String> relations = new ArrayList<>();
    List<String> expected = new ArrayList<>(PARTITIONS);
    expected.add(0, "signer_key");
    try (Connection admin = keystore.admin();
        PreparedStatement statement =
            admin.prepareStatement(
                "SELECT a.attstattarget IS NOT DISTINCT FROM 0 FROM pg_attribute a"
                    + " WHERE a.attrelid = ('public.' || ?)::regclass"
                    + " AND a.attname = 'wrapped_key'")) {
      for (String relation : expected) {
        statement.setString(1, relation);
        try (ResultSet result = statement.executeQuery()) {
          assertThat(result.next()).as(relation).isTrue();
          if (!result.getBoolean(1)) {
            relations.add(relation);
          }
        }
      }
    }
    return relations;
  }

  private static long pgStats(Connection reader, String table, String column, boolean inherited)
      throws SQLException {
    try (PreparedStatement statement =
        reader.prepareStatement(
            "SELECT count(*) FROM pg_stats WHERE schemaname = 'public' AND tablename = ?"
                + " AND attname = ? AND inherited = ?")) {
      statement.setString(1, table);
      statement.setString(2, column);
      statement.setBoolean(3, inherited);
      try (ResultSet result = statement.executeQuery()) {
        result.next();
        return result.getLong(1);
      }
    }
  }

  /** Espera o autovacuum analisar cada partição, com prazo. */
  private static void awaitAutoanalyzeOfEveryPartition() throws Exception {
    long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(90);
    while (System.nanoTime() < deadline) {
      try (Connection admin = keystore.admin();
          Statement statement = admin.createStatement();
          ResultSet result =
              statement.executeQuery(
                  "SELECT count(*) FROM pg_stat_user_tables WHERE relname LIKE 'signer\\_key\\_p%'"
                      + " AND autoanalyze_count > 0")) {
        result.next();
        if (result.getInt(1) == PARTITIONS.size()) {
          return;
        }
      }
      Thread.sleep(200);
    }
    throw new IllegalStateException("autovacuum did not analyze every partition");
  }

  @Test
  void migrationClearsStatisticsGatheredBeforeIt() throws Exception {
    String database = "okei_keystore_statistics";
    String url = keystore.createDatabase(database);
    keystore.flyway(url).target("3").load().migrate();
    try (Connection admin =
        DriverManager.getConnection(url, KEYSTORE.getUsername(), KEYSTORE.getPassword())) {
      insertKek(admin, 1);
      for (int i = 0; i < 120; i++) {
        insertSignerKey(admin, UUID.randomUUID(), UUID.randomUUID(), "sandbox", randomBytes(60), 1);
      }
      try (Statement statement = admin.createStatement()) {
        statement.execute("ANALYZE public.signer_key");
        statement.execute("ANALYZE public.kek");
      }
      assertThat(secretStatisticsRows(admin)).as("antes da migração").isEqualTo(2);
    }

    // Até a V5: a conversão da V6 recusa a tabela com linha.
    keystore.flyway(url).target("5").load().migrate();

    try (Connection admin =
        DriverManager.getConnection(url, KEYSTORE.getUsername(), KEYSTORE.getPassword())) {
      assertThat(secretStatisticsRows(admin)).isZero();
      try (Statement statement = admin.createStatement()) {
        statement.execute("ANALYZE public.signer_key");
      }
      assertThat(secretStatisticsRows(admin)).isZero();
    }
  }

  private static long secretStatisticsRows(Connection admin) throws SQLException {
    return statisticsRows(admin, "signer_key", "wrapped_key")
        + statisticsRows(admin, "kek", "wrapped_data_key");
  }

  private static long statisticsRows(Connection admin, String table, String column)
      throws SQLException {
    try (PreparedStatement statement =
        admin.prepareStatement(
            "SELECT count(*) FROM pg_statistic s"
                + " JOIN pg_attribute a ON a.attrelid = s.starelid AND a.attnum = s.staattnum"
                + " WHERE s.starelid = ('public.' || ?)::regclass AND a.attname = ?")) {
      statement.setString(1, table);
      statement.setString(2, column);
      try (ResultSet result = statement.executeQuery()) {
        result.next();
        return result.getLong(1);
      }
    }
  }

  private static byte[] randomBytes(int length) {
    byte[] bytes = new byte[length];
    new java.security.SecureRandom().nextBytes(bytes);
    return bytes;
  }

  @Test
  void runtimeRoleHasSessionTimeoutsSoNoSessionHoldsTheCleanupHorizon() throws Exception {
    try (Connection app = keystore.app();
        Statement statement = app.createStatement()) {
      try (ResultSet result = statement.executeQuery("SHOW idle_in_transaction_session_timeout")) {
        result.next();
        assertThat(result.getString(1)).isEqualTo("30s");
      }
      try (ResultSet result = statement.executeQuery("SHOW statement_timeout")) {
        result.next();
        assertThat(result.getString(1)).isEqualTo("3s");
      }
    }
  }

  // Tabela particionada

  /** Restrições da signer_key, iguais na pai e em cada partição. Lista fixa. */
  private static final Set<String> SIGNER_KEY_CONSTRAINTS =
      Set.of(
          "c CHECK ((environment = ANY (ARRAY['production'::text, 'sandbox'::text])))",
          "c CHECK ((octet_length(wrapped_key) = 60))",
          "f FOREIGN KEY (kek_version) REFERENCES kek(version)",
          "p PRIMARY KEY (key_ref)");

  @Test
  void signerKeyIsHashPartitionedInSixteenWithTheProtectionsOnEveryPartition() throws Exception {
    try (Connection admin = keystore.admin();
        Statement statement = admin.createStatement()) {
      try (ResultSet result =
          statement.executeQuery(
              "SELECT p.partstrat, p.partnatts, a.attname FROM pg_partitioned_table p"
                  + " JOIN pg_attribute a ON a.attrelid = p.partrelid AND a.attnum = p.partattrs[0]"
                  + " WHERE p.partrelid = 'public.signer_key'::regclass")) {
        assertThat(result.next()).isTrue();
        assertThat(result.getString(1)).isEqualTo("h");
        assertThat(result.getInt(2)).isEqualTo(1);
        assertThat(result.getString(3)).isEqualTo("key_ref");
      }
      Map<String, String> bounds = new java.util.TreeMap<>();
      try (ResultSet result =
          statement.executeQuery(
              "SELECT c.relname, pg_get_expr(c.relpartbound, c.oid) FROM pg_inherits i"
                  + " JOIN pg_class c ON c.oid = i.inhrelid"
                  + " WHERE i.inhparent = 'public.signer_key'::regclass")) {
        while (result.next()) {
          bounds.put(result.getString(1), result.getString(2));
        }
      }
      Map<String, String> expected = new java.util.TreeMap<>();
      for (int remainder = 0; remainder < PARTITIONS.size(); remainder++) {
        expected.put(
            PARTITIONS.get(remainder), "FOR VALUES WITH (modulus 16, remainder " + remainder + ")");
      }
      assertThat(bounds)
          .as("16 partições, restos 0 a 15 sem lacuna nem repetição")
          .isEqualTo(expected);
    }
    List<String> relations = new ArrayList<>(PARTITIONS);
    relations.add(0, "signer_key");
    try (Connection admin = keystore.admin();
        PreparedStatement constraints =
            admin.prepareStatement(
                "SELECT contype::text || ' ' || pg_get_constraintdef(oid) FROM pg_constraint"
                    + " WHERE conrelid = ('public.' || ?)::regclass AND contype <> 'n'");
        PreparedStatement facts =
            admin.prepareStatement(
                "SELECT pg_get_userbyid(c.relowner),"
                    + " EXISTS (SELECT 1 FROM pg_index x"
                    + "   JOIN pg_attribute k ON k.attrelid = x.indrelid AND k.attnum = x.indkey[0]"
                    + "   WHERE x.indrelid = c.oid AND x.indisprimary AND x.indisvalid"
                    + "   AND x.indnkeyatts = 1 AND k.attname = 'key_ref')"
                    + " FROM pg_class c WHERE c.oid = ('public.' || ?)::regclass")) {
      for (String relation : relations) {
        constraints.setString(1, relation);
        Set<String> found = new TreeSet<>();
        try (ResultSet result = constraints.executeQuery()) {
          while (result.next()) {
            found.add(result.getString(1));
          }
        }
        assertThat(found).as(relation).isEqualTo(SIGNER_KEY_CONSTRAINTS);
        facts.setString(1, relation);
        try (ResultSet result = facts.executeQuery()) {
          assertThat(result.next()).isTrue();
          assertThat(result.getString(1)).as(relation + " dono").isEqualTo("ks_migrator");
          assertThat(result.getBoolean(2)).as(relation + " chave primária").isTrue();
        }
      }
    }
  }

  /**
   * A conversão recusa a tabela com linha: a migração falha, a tabela fica como estava (mesma
   * linha, mesmo arquivo), e a mensagem manda recriar o ambiente sem trazer o key_ref nem a
   * wrapped_key. Controle: com a tabela vazia, converte.
   */
  @Test
  void conversionRefusesATableWithARowAndLeavesItAsItWas() throws Exception {
    String database = "okei_keystore_refusal";
    String url = keystore.createDatabase(database);
    keystore.flyway(url).target("5").load().migrate();
    UUID keyRef = UUID.randomUUID();
    byte[] wrapped = randomBytes(60);
    long relfilenode;
    try (Connection admin =
        DriverManager.getConnection(url, KEYSTORE.getUsername(), KEYSTORE.getPassword())) {
      insertKek(admin, 1);
      insertSignerKey(admin, keyRef, UUID.randomUUID(), "production", wrapped);
      relfilenode = signerKeyFile(admin);
    }

    assertThatThrownBy(() -> keystore.flyway(url).load().migrate())
        .isInstanceOf(org.flywaydb.core.api.FlywayException.class)
        .satisfies(failure -> {
          StringBuilder text = new StringBuilder();
          for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            text.append(cause).append('\n');
          }
          assertThat(text.toString())
              .contains("docker compose down -v")
              .doesNotContain(keyRef.toString())
              .doesNotContainIgnoringCase(java.util.HexFormat.of().formatHex(wrapped));
        });

    try (Connection admin =
            DriverManager.getConnection(url, KEYSTORE.getUsername(), KEYSTORE.getPassword());
        Statement statement = admin.createStatement()) {
      try (ResultSet result =
          statement.executeQuery(
              "SELECT relkind FROM pg_class WHERE oid = 'public.signer_key'::regclass")) {
        result.next();
        assertThat(result.getString(1)).isEqualTo("r");
      }
      assertThat(signerKeyFile(admin)).isEqualTo(relfilenode);
      try (ResultSet result =
          statement.executeQuery("SELECT key_ref, wrapped_key FROM signer_key")) {
        assertThat(result.next()).isTrue();
        assertThat(result.getObject(1, UUID.class)).isEqualTo(keyRef);
        assertThat(result.getBytes(2)).isEqualTo(wrapped);
        assertThat(result.next()).isFalse();
      }
      statement.execute("DELETE FROM signer_key");
    }

    keystore.flyway(url).load().migrate();
    try (Connection admin =
            DriverManager.getConnection(url, KEYSTORE.getUsername(), KEYSTORE.getPassword());
        Statement statement = admin.createStatement();
        ResultSet result =
            statement.executeQuery(
                "SELECT relkind, (SELECT count(*) FROM pg_inherits"
                    + " WHERE inhparent = 'public.signer_key'::regclass)"
                    + " FROM pg_class WHERE oid = 'public.signer_key'::regclass")) {
      result.next();
      assertThat(result.getString(1)).isEqualTo("p");
      assertThat(result.getInt(2)).isEqualTo(16);
    }
  }

  private static long signerKeyFile(Connection admin) throws SQLException {
    try (Statement statement = admin.createStatement();
        ResultSet result =
            statement.executeQuery(
                "SELECT relfilenode FROM pg_class WHERE oid = 'public.signer_key'::regclass")) {
      result.next();
      return result.getLong(1);
    }
  }

  /**
   * Isca pelo papel real ks_app, com SQL direto: DELETE na pai e em cada uma das 16 partições pelo
   * nome sai com 42501, e as chaves continuam lá. Controle: a destruição pela função apaga a mesma
   * chave e grava a lápide.
   */
  @Test
  void runtimeRoleCannotDeleteFromTheParentNorFromAnyPartitionByName() throws Exception {
    Map<String, UUID> byPartition = new java.util.TreeMap<>();
    try (Connection app = keystore.app()) {
      insertKek(app, 79);
      for (int remainder = 0; remainder < PARTITIONS.size(); remainder++) {
        UUID keyRef = keyRefIn(remainder);
        insertSignerKey(app, keyRef, UUID.randomUUID(), "sandbox", randomBytes(60), 79);
        byPartition.put(PARTITIONS.get(remainder), keyRef);
      }
      try (Statement statement = app.createStatement()) {
        for (Map.Entry<String, UUID> entry : byPartition.entrySet()) {
          String where = " WHERE key_ref = '" + entry.getValue() + "'";
          assertThat(sqlState(() -> statement.execute("DELETE FROM signer_key" + where)))
              .isEqualTo("42501");
          assertThat(sqlState(() -> statement.execute("DELETE FROM " + entry.getKey() + where)))
              .as(entry.getKey())
              .isEqualTo("42501");
          assertThat(
                  sqlState(() ->
                      statement.execute(
                          "UPDATE " + entry.getKey() + " SET account_id = account_id" + where)))
              .isEqualTo("42501");
          // Sem filtro: o DELETE sem WHERE só exige o privilégio de DELETE na partição.
          assertThat(sqlState(() -> statement.execute("DELETE FROM " + entry.getKey())))
              .as(entry.getKey() + " sem filtro")
              .isEqualTo("42501");
          assertThat(sqlState(() -> statement.execute("TRUNCATE " + entry.getKey())))
              .isEqualTo("42501");
          assertThat(sqlState(() -> statement.executeQuery("SELECT * FROM " + entry.getKey())))
              .isEqualTo("42501");
        }
      }
    }
    try (Connection admin = keystore.admin();
        PreparedStatement statement =
            admin.prepareStatement(
                "SELECT tableoid::regclass::text FROM signer_key WHERE key_ref = ?")) {
      for (Map.Entry<String, UUID> entry : byPartition.entrySet()) {
        statement.setObject(1, entry.getValue());
        try (ResultSet result = statement.executeQuery()) {
          assertThat(result.next()).as(entry.getKey()).isTrue();
          assertThat(result.getString(1)).isEqualTo(entry.getKey());
        }
      }
    }

    UUID destroyed = byPartition.get("signer_key_p07");
    try (Connection app = keystore.app();
        PreparedStatement destroy = app.prepareStatement("SELECT destroy_signer_key(?, ?, ?)")) {
      destroy.setObject(1, destroyed);
      destroy.setTimestamp(2, Timestamp.from(Instant.parse("2026-12-13T10:00:00Z")));
      destroy.setString(3, "retention");
      try (ResultSet result = destroy.executeQuery()) {
        result.next();
        assertThat(result.getBoolean(1)).isTrue();
      }
    }
    try (Connection admin = keystore.admin();
        Statement statement = admin.createStatement();
        ResultSet result =
            statement.executeQuery(
                "SELECT (SELECT count(*) FROM signer_key_p07 WHERE key_ref = '"
                    + destroyed
                    + "'), (SELECT count(*) FROM tombstone_log WHERE key_ref = '"
                    + destroyed
                    + "')")) {
      result.next();
      assertThat(result.getInt(1)).isZero();
      assertThat(result.getInt(2)).isEqualTo(1);
    }
  }

  private static UUID keyRefIn(int remainder) throws SQLException {
    try (Connection admin = keystore.admin();
        PreparedStatement statement =
            admin.prepareStatement(
                "SELECT satisfies_hash_partition('public.signer_key'::regclass, 16, ?, ?::uuid)")) {
      while (true) {
        UUID candidate = UUID.randomUUID();
        statement.setInt(1, remainder);
        statement.setObject(2, candidate);
        try (ResultSet result = statement.executeQuery()) {
          result.next();
          if (result.getBoolean(1)) {
            return candidate;
          }
        }
      }
    }
  }

  /**
   * O plano genérico de um comando preparado trava todas as partições ao executar; o ks_app planeja
   * cada execução com os valores, e a poda deixa só a partição da chave.
   */
  @Test
  void runtimeRolePlansEveryExecutionWithItsValues() throws Exception {
    try (Connection admin = keystore.admin();
        Statement statement = admin.createStatement();
        ResultSet result =
            statement.executeQuery(
                "SELECT setconfig::text FROM pg_db_role_setting"
                    + " WHERE setrole = 'ks_app'::regrole")) {
      assertThat(result.next()).isTrue();
      assertThat(result.getString(1)).contains("plan_cache_mode=force_custom_plan");
    }
    try (Connection app = keystore.app();
        Statement statement = app.createStatement();
        ResultSet result = statement.executeQuery("SHOW plan_cache_mode")) {
      result.next();
      assertThat(result.getString(1)).isEqualTo("force_custom_plan");
    }
  }

  /**
   * Estado da reescrita: as 16 linhas, uma por resto. O ks_app não lê nem altera; o ks_maintainer
   * lê e atualiza só as quatro colunas de estado, sem inserir, apagar, esvaziar nem mudar o resto,
   * e o código de erro só aceita a lista fixa.
   */
  @Test
  void rewriteStateHasOneRowPerRemainderAndOnlyTheMaintainerUpdatesItsStateColumns()
      throws Exception {
    try (Connection admin = keystore.admin();
        Statement statement = admin.createStatement();
        ResultSet result =
            statement.executeQuery(
                "SELECT string_agg(partition_remainder::text, ',' ORDER BY partition_remainder)"
                    + " FROM signer_key_rewrite")) {
      result.next();
      assertThat(result.getString(1)).isEqualTo("0,1,2,3,4,5,6,7,8,9,10,11,12,13,14,15");
    }
    try (Connection app = keystore.app();
        Statement statement = app.createStatement()) {
      assertThat(sqlState(() -> statement.executeQuery("SELECT * FROM signer_key_rewrite")))
          .isEqualTo("42501");
      assertThat(
              sqlState(
                  () -> statement.execute("UPDATE signer_key_rewrite SET last_success_at = now()")))
          .isEqualTo("42501");
    }
    try (Connection maintainer = keystore.connectAs("ks_maintainer");
        Statement statement = maintainer.createStatement()) {
      maintainer.setAutoCommit(false);
      assertThat(
              sqlState(() ->
                  statement.execute(
                      "UPDATE signer_key_rewrite SET consecutive_failures = 1,"
                          + " last_error_code = 'lock_timeout' WHERE partition_remainder = 3")))
          .isEqualTo("no error");
      maintainer.rollback();
      assertThat(
              sqlState(() ->
                  statement.execute(
                      "UPDATE signer_key_rewrite SET partition_remainder = 20"
                          + " WHERE partition_remainder = 3")))
          .isEqualTo("42501");
      maintainer.rollback();
      assertThat(
              sqlState(() ->
                  statement.execute(
                      "UPDATE signer_key_rewrite SET last_error_code = 'free text'"
                          + " WHERE partition_remainder = 3")))
          .isEqualTo("23514");
      maintainer.rollback();
      assertThat(sqlState(() -> statement.execute("INSERT INTO signer_key_rewrite VALUES (16)")))
          .isEqualTo("42501");
      maintainer.rollback();
      assertThat(sqlState(() -> statement.execute("DELETE FROM signer_key_rewrite")))
          .isEqualTo("42501");
      maintainer.rollback();
      assertThat(sqlState(() -> statement.execute("TRUNCATE signer_key_rewrite")))
          .isEqualTo("42501");
      maintainer.rollback();
    }
  }

  // Estado do ciclo de WAL e grants do WAL

  /** Tarefas aceitas na maintenance_run. Lista fixa, nunca lida da migração. */
  private static final List<String> MAINTENANCE_TASKS = List.of("signer_key_rewrite", "wal_cycle");

  /** Papéis de que cada papel do keystore é membro, direto ou herdado. Matriz fixa. */
  private static final Map<String, Set<String>> MEMBERSHIPS =
      Map.of(
          "ks_maintainer", Set.of("pg_checkpoint"),
          "ks_app", Set.of(),
          "ks_migrator", Set.of());

  /**
   * Papéis predefinidos que nenhum papel do keystore tem, nem herdado, além do pg_checkpoint, que
   * só o ks_maintainer tem. Lista fixa.
   */
  private static final List<String> FORBIDDEN_PREDEFINED_ROLES =
      List.of(
          "pg_read_server_files",
          "pg_write_server_files",
          "pg_execute_server_program",
          "pg_read_all_data",
          "pg_write_all_data",
          "pg_monitor",
          "pg_read_all_settings",
          "pg_read_all_stats",
          "pg_stat_scan_tables",
          "pg_signal_backend",
          "pg_maintain",
          "pg_create_subscription",
          "pg_use_reserved_connections",
          "pg_signal_autovacuum_worker",
          "pg_database_owner");

  /** Funções do pg_catalog com grant a papel do keystore. Lista fixa. */
  private static final Set<String> CATALOG_FUNCTION_GRANTS =
      Set.of("ks_maintainer pg_ls_waldir EXECUTE", "ks_maintainer pg_switch_wal EXECUTE");

  /**
   * A maintenance_run aceita só as tarefas da lista fixa, tem a linha wal_cycle com beat 0 e o
   * resto nulo, as três contagens NOT NULL com DEFAULT 0 e succeeded_at nulável. Dono ks_migrator,
   * sem RLS. Isca: tarefa fora da lista sai com 23514 pelo dono; controle: as duas da lista entram.
   * O ks_maintainer não insere, não apaga e não esvazia.
   */
  @Test
  void maintenanceRunAcceptsOnlyTheFixedTasksAndHoldsTheWalCycleRow() throws Exception {
    try (Connection admin = keystore.admin();
        Statement statement = admin.createStatement()) {
      try (ResultSet result =
          statement.executeQuery(
              "SELECT task, succeeded_at, pending_since, beat FROM maintenance_run"
                  + " WHERE task = 'wal_cycle'")) {
        assertThat(result.next()).isTrue();
        assertThat(result.getTimestamp(2)).isNull();
        assertThat(result.getTimestamp(3)).isNull();
        assertThat(result.getLong(4)).isZero();
        assertThat(result.next()).isFalse();
      }
      try (ResultSet result =
          statement.executeQuery(
              "SELECT a.attname, a.attnotnull, pg_get_expr(d.adbin, d.adrelid)"
                  + " FROM pg_attribute a LEFT JOIN pg_attrdef d"
                  + " ON d.adrelid = a.attrelid AND d.adnum = a.attnum"
                  + " WHERE a.attrelid = 'public.maintenance_run'::regclass AND a.attnum > 0"
                  + " AND NOT a.attisdropped ORDER BY a.attnum")) {
        List<String> facts = new ArrayList<>();
        while (result.next()) {
          facts.add(result.getString(1) + " " + result.getBoolean(2) + " " + result.getString(3));
        }
        assertThat(facts)
            .containsExactly(
                "task true null",
                "succeeded_at false null",
                "pending_since false null",
                "beat true 0",
                "requests true 0",
                "completions true 0");
      }
      try (ResultSet result =
          statement.executeQuery(
              "SELECT pg_get_userbyid(relowner), relrowsecurity, relforcerowsecurity FROM pg_class"
                  + " WHERE oid = 'public.maintenance_run'::regclass")) {
        assertThat(result.next()).isTrue();
        assertThat(result.getString(1)).isEqualTo("ks_migrator");
        assertThat(result.getBoolean(2)).isFalse();
        assertThat(result.getBoolean(3)).isFalse();
      }
    }
    try (Connection maintainer = keystore.connectAs("ks_maintainer");
        Statement statement = maintainer.createStatement()) {
      maintainer.setAutoCommit(false);
      assertThat(
              sqlState(() ->
                  statement.execute(
                      "INSERT INTO maintenance_run (task) VALUES ('signer_key_rewrite')")))
          .isEqualTo("42501");
      maintainer.rollback();
      assertThat(sqlState(() -> statement.execute("DELETE FROM maintenance_run")))
          .isEqualTo("42501");
      maintainer.rollback();
      assertThat(sqlState(() -> statement.execute("TRUNCATE maintenance_run"))).isEqualTo("42501");
      maintainer.rollback();
      assertThat(
              sqlState(() ->
                  statement.execute(
                      "UPDATE maintenance_run SET beat = NULL WHERE task = 'wal_cycle'")))
          .isEqualTo("23502");
      maintainer.rollback();
    }
    try (Connection admin = keystore.admin()) {
      for (String task : List.of("x", "wal_cycle_extra")) {
        assertThat(asOwner(admin, "INSERT INTO maintenance_run (task) VALUES ('" + task + "')"))
            .as(task)
            .isEqualTo("23514");
      }
      for (String task : MAINTENANCE_TASKS) {
        assertThat(
                asOwner(
                    admin,
                    "INSERT INTO maintenance_run (task) VALUES ('"
                        + task
                        + "') ON CONFLICT (task) DO UPDATE SET beat = maintenance_run.beat"))
            .as(task)
            .isEqualTo("no error");
      }
    }
  }

  // Instantes da maintenance_run pelo relógio do banco

  /** SQLSTATE do comando pelo dono da tabela, numa transação desfeita. */
  private static String asOwner(Connection admin, String sql) throws Exception {
    admin.setAutoCommit(false);
    try (Statement statement = admin.createStatement()) {
      statement.execute("SET LOCAL ROLE ks_migrator");
      return sqlState(() -> statement.execute(sql));
    } finally {
      admin.rollback();
      admin.setAutoCommit(true);
    }
  }

  /** O gatilho recusa o instante trazido por quem grava, pelo dono e pelo administrador. */
  @Test
  void maintenanceRunRefusesAnInstantFromOutside() throws Exception {
    List<String> refused =
        List.of(
            "INSERT INTO maintenance_run (task, succeeded_at)"
                + " VALUES ('signer_key_rewrite', now())",
            "INSERT INTO maintenance_run (task, pending_since)"
                + " VALUES ('signer_key_rewrite', now())",
            "UPDATE maintenance_run SET succeeded_at = now() + interval '30 days'"
                + " WHERE task = 'wal_cycle'",
            "UPDATE maintenance_run SET pending_since = now() WHERE task = 'wal_cycle'",
            "UPDATE maintenance_run SET requests = requests + 1, pending_since = now()"
                + " WHERE task = 'wal_cycle'");
    try (Connection admin = keystore.admin();
        Statement statement = admin.createStatement()) {
      for (String sql : refused) {
        assertThat(asOwner(admin, sql)).as(sql).isEqualTo("MR001");
        assertThat(sqlState(() -> statement.execute(sql))).as("admin: " + sql).isEqualTo("MR001");
      }
    }
    try (Connection maintainer = keystore.connectAs("ks_maintainer");
        Statement statement = maintainer.createStatement()) {
      for (String column : List.of("succeeded_at", "pending_since")) {
        assertThat(
                sqlState(() ->
                    statement.execute(
                        "UPDATE maintenance_run SET "
                            + column
                            + " = now()"
                            + " WHERE task = 'wal_cycle'")))
            .as(column)
            .isEqualTo("42501");
      }
    }
  }

  /** Uma contagem por comando, só para a frente, e conclusão só com pedido pendente. */
  @Test
  void maintenanceRunCountsOneRequestOrOneCompletionAtATime() throws Exception {
    keystore.setWalCycle("NULL", "NULL");
    List<String> refused =
        List.of(
            "requests = requests - 1",
            "requests = requests + 2",
            "completions = completions - 1",
            "completions = completions + 1",
            "requests = requests + 1, completions = completions + 1");
    try (Connection maintainer = keystore.connectAs("ks_maintainer");
        Statement statement = maintainer.createStatement()) {
      for (String change : refused) {
        assertThat(sqlState(() -> statement.execute(wal(change)))).as(change).isEqualTo("MR002");
      }
      statement.execute(wal("requests = requests + 1"));
      Instant requested = walInstant(statement, "pending_since");
      assertThat(secondsAgo(statement, "pending_since")).isBetween(0.0, 60.0);
      statement.execute(wal("requests = requests + 1"));
      assertThat(walInstant(statement, "pending_since"))
          .as("o pedido que já existe não anda")
          .isEqualTo(requested);
      statement.execute(wal("beat = beat + 1"));
      assertThat(walInstant(statement, "pending_since")).isEqualTo(requested);
      assertThat(walInstant(statement, "succeeded_at")).isNull();

      statement.execute(wal("completions = completions + 1"));
      assertThat(walInstant(statement, "pending_since")).isNull();
      assertThat(walInstant(statement, "succeeded_at")).isAfter(requested);
      assertThat(secondsAgo(statement, "succeeded_at")).isBetween(0.0, 60.0);
      assertThat(sqlState(() -> statement.execute(wal("completions = completions + 1"))))
          .as("a segunda conclusão do mesmo pedido")
          .isEqualTo("MR002");
    } finally {
      keystore.setWalCycle("NULL", "NULL");
    }
  }

  /**
   * O relógio do banco estava 30 dias adiantado numa conclusão e foi corrigido: a conclusão
   * seguinte grava o instante certo, mesmo menor que o anterior.
   */
  @Test
  void maintenanceRunCorrectsAnInstantLeftInTheFuture() throws Exception {
    keystore.setWalCycle("NULL", "statement_timestamp() + interval '30 days'");
    try (Connection maintainer = keystore.connectAs("ks_maintainer");
        Statement statement = maintainer.createStatement()) {
      assertThat(secondsAgo(statement, "succeeded_at")).isNegative();
      statement.execute(wal("requests = requests + 1"));
      statement.execute(wal("completions = completions + 1"));
      assertThat(secondsAgo(statement, "succeeded_at")).isBetween(0.0, 60.0);
    } finally {
      keystore.setWalCycle("NULL", "NULL");
    }
  }

  private static String wal(String change) {
    return "UPDATE maintenance_run SET " + change + " WHERE task = 'wal_cycle'";
  }

  private static Instant walInstant(Statement statement, String column) throws SQLException {
    try (ResultSet result =
        statement.executeQuery(
            "SELECT " + column + " FROM maintenance_run WHERE task = 'wal_cycle'")) {
      result.next();
      Timestamp value = result.getTimestamp(1);
      return value == null ? null : value.toInstant();
    }
  }

  private static double secondsAgo(Statement statement, String column) throws SQLException {
    try (ResultSet result =
        statement.executeQuery(
            "SELECT EXTRACT(EPOCH FROM statement_timestamp() - "
                + column
                + ") FROM maintenance_run WHERE task = 'wal_cycle'")) {
      result.next();
      return result.getDouble(1);
    }
  }

  /**
   * A migração roda sobre um keystore que já tem a linha da reescrita da V5: a linha fica como
   * estava, com beat 0 e pending_since nulo, e a linha wal_cycle nasce.
   */
  @Test
  void walCycleMigrationKeepsTheRowsAlreadyInTheMaintenanceRun() throws Exception {
    String database = "okei_keystore_wal_cycle";
    String url = keystore.createDatabase(database);
    keystore.flyway(url).target("7").load().migrate();
    Instant rewritten = Instant.parse("2026-12-12T03:00:00.123456Z");
    try (Connection admin =
            DriverManager.getConnection(url, KEYSTORE.getUsername(), KEYSTORE.getPassword());
        PreparedStatement insert =
            admin.prepareStatement(
                "INSERT INTO maintenance_run (task, succeeded_at)"
                    + " VALUES ('signer_key_rewrite', ?)")) {
      insert.setTimestamp(1, Timestamp.from(rewritten));
      insert.executeUpdate();
    }

    keystore.flyway(url).load().migrate();

    try (Connection admin =
            DriverManager.getConnection(url, KEYSTORE.getUsername(), KEYSTORE.getPassword());
        Statement statement = admin.createStatement();
        ResultSet result =
            statement.executeQuery(
                "SELECT task, succeeded_at, pending_since, beat FROM maintenance_run"
                    + " ORDER BY task")) {
      assertThat(result.next()).isTrue();
      assertThat(result.getString(1)).isEqualTo("signer_key_rewrite");
      assertThat(result.getTimestamp(2).toInstant()).isEqualTo(rewritten);
      assertThat(result.getTimestamp(3)).isNull();
      assertThat(result.getLong(4)).isZero();
      assertThat(result.next()).isTrue();
      assertThat(result.getString(1)).isEqualTo("wal_cycle");
      assertThat(result.getTimestamp(2)).isNull();
      assertThat(result.getTimestamp(3)).isNull();
      assertThat(result.getLong(4)).isZero();
      assertThat(result.next()).isFalse();
    }
  }

  /** A filiação direta de cada papel é a da lista do código, que a migração também confere. */
  @Test
  void everyKeystoreRoleHasExactlyTheExpectedMemberships() throws Exception {
    try (Connection admin = keystore.admin()) {
      assertThat(RoleCatalog.membershipDifferences(admin, "ks_")).isEmpty();

      admin.setAutoCommit(false);
      try (Statement statement = admin.createStatement()) {
        statement.execute("GRANT pg_monitor TO ks_maintainer");

        assertThat(RoleCatalog.membershipDifferences(admin, "ks_"))
            .containsExactly("ks_maintainer é membro de pg_monitor");
      } finally {
        admin.rollback();
      }
    }
  }

  /** Só o administrador que migra é membro do dono das tabelas. Um membro a mais aparece. */
  @Test
  void onlyTheMigratingAdministratorIsAMemberOfTheKeystoreOwner() throws Exception {
    String administrator = keystore.migrationUser();
    String expected = "ks_migrator <- " + administrator + " set=true inherit=true admin=false";
    try (Connection admin = keystore.admin()) {
      assertThat(RoleCatalog.membersOf(admin, administrator, "ks_")).containsExactly(expected);
      assertThat(RoleCatalog.creatorsInPublicSchema(admin, "ks_")).containsExactly("ks_migrator");

      admin.setAutoCommit(false);
      try (Statement statement = admin.createStatement()) {
        statement.execute("CREATE ROLE bait_member");
        statement.execute("GRANT ks_migrator, ks_app TO bait_member WITH SET FALSE, INHERIT FALSE");

        assertThat(RoleCatalog.membersOf(admin, administrator, "ks_"))
            .containsExactly(
                "ks_app <- bait_member set=false inherit=false admin=false",
                "ks_migrator <- bait_member set=false inherit=false admin=false",
                expected);
      } finally {
        admin.rollback();
      }
    }
  }

  /**
   * Grants do WAL, por catálogo: o ks_maintainer executa pg_switch_wal() e pg_ls_waldir() e é
   * membro só do pg_checkpoint; o ks_app e o ks_migrator não têm nenhum dos dois nem papel
   * predefinido; nenhum papel do keystore tem um papel da lista fixa, nem herdado.
   */
  @Test
  void walGrantsAreExactlyTheFixedMatrix() throws Exception {
    Set<String> catalogGrants = new TreeSet<>();
    try (Connection admin = keystore.admin();
        Statement statement = admin.createStatement()) {
      try (ResultSet result =
          statement.executeQuery(
              "SELECT grantee.rolname, p.proname, acl.privilege_type FROM pg_proc p"
                  + " JOIN pg_namespace n ON n.oid = p.pronamespace AND n.nspname = 'pg_catalog'"
                  + " CROSS JOIN LATERAL aclexplode(p.proacl) acl"
                  + " JOIN pg_roles grantee ON grantee.oid = acl.grantee"
                  + " WHERE grantee.rolname LIKE 'ks\\_%'")) {
        while (result.next()) {
          catalogGrants.add(
              result.getString(1) + " " + result.getString(2) + " " + result.getString(3));
        }
      }
      for (Map.Entry<String, Set<String>> entry : MEMBERSHIPS.entrySet()) {
        Set<String> memberOf = new TreeSet<>();
        try (ResultSet result =
            statement.executeQuery(
                "SELECT r.rolname FROM pg_roles r WHERE r.rolname <> '"
                    + entry.getKey()
                    + "' AND pg_has_role('"
                    + entry.getKey()
                    + "', r.oid, 'MEMBER')")) {
          while (result.next()) {
            memberOf.add(result.getString(1));
          }
        }
        assertThat(memberOf).as(entry.getKey()).isEqualTo(entry.getValue());
        for (String predefined : FORBIDDEN_PREDEFINED_ROLES) {
          try (ResultSet result =
              statement.executeQuery(
                  "SELECT pg_has_role('" + entry.getKey() + "', '" + predefined + "', 'MEMBER')")) {
            result.next();
            assertThat(result.getBoolean(1)).as(entry.getKey() + " " + predefined).isFalse();
          }
        }
      }
      try (ResultSet result =
          statement.executeQuery(
              "SELECT rolname, has_function_privilege(rolname, 'pg_catalog.pg_switch_wal()',"
                  + " 'EXECUTE'), has_function_privilege(rolname, 'pg_catalog.pg_ls_waldir()',"
                  + " 'EXECUTE'), has_function_privilege(rolname,"
                  + " 'pg_catalog.pg_read_binary_file(text)', 'EXECUTE'),"
                  + " has_table_privilege(rolname, 'public.maintenance_run',"
                  + " 'SELECT, INSERT, UPDATE, DELETE, TRUNCATE')"
                  + " FROM pg_roles WHERE rolname IN ('ks_app', 'ks_maintainer') ORDER BY 1")) {
        assertThat(result.next()).isTrue();
        assertThat(result.getString(1)).isEqualTo("ks_app");
        for (int column = 2; column <= 5; column++) {
          assertThat(result.getBoolean(column)).as("ks_app " + column).isFalse();
        }
        assertThat(result.next()).isTrue();
        assertThat(result.getString(1)).isEqualTo("ks_maintainer");
        assertThat(result.getBoolean(2)).isTrue();
        assertThat(result.getBoolean(3)).isTrue();
        assertThat(result.getBoolean(4)).isFalse();
      }
    }

    assertThat(catalogGrants).isEqualTo(CATALOG_FUNCTION_GRANTS);
  }

  /**
   * Iscas pelos papéis reais, com SQL direto. O ks_maintainer lista o pg_wal, troca de segmento e
   * faz CHECKPOINT, mas não lê um segmento com pg_read_binary_file (42501). O ks_app recebe 42501
   * em pg_switch_wal(), pg_ls_waldir(), CHECKPOINT e em SELECT e UPDATE na maintenance_run.
   */
  @Test
  void onlyTheMaintainerCyclesTheWalAndNobodyReadsTheSegments() throws Exception {
    String segment;
    try (Connection maintainer = keystore.connectAs("ks_maintainer");
        Statement statement = maintainer.createStatement()) {
      try (ResultSet result =
          statement.executeQuery(
              "SELECT name FROM pg_ls_waldir() WHERE name ~ '^[0-9A-F]{24}$' ORDER BY name"
                  + " LIMIT 1")) {
        assertThat(result.next()).isTrue();
        segment = result.getString(1);
      }
      assertThat(sqlState(() -> statement.executeQuery("SELECT pg_switch_wal()").close()))
          .isEqualTo("no error");
      assertThat(sqlState(() -> statement.execute("CHECKPOINT"))).isEqualTo("no error");
      assertThat(
              sqlState(() ->
                  statement
                      .executeQuery("SELECT pg_read_binary_file('pg_wal/" + segment + "')")
                      .close()))
          .isEqualTo("42501");
      assertThat(
              sqlState(() ->
                  statement
                      .executeQuery("SELECT pg_read_binary_file('pg_wal/" + segment + "', 0, 60)")
                      .close()))
          .isEqualTo("42501");
    }
    try (Connection app = keystore.app();
        Statement statement = app.createStatement()) {
      assertThat(sqlState(() -> statement.executeQuery("SELECT pg_switch_wal()").close()))
          .isEqualTo("42501");
      assertThat(sqlState(() -> statement.executeQuery("SELECT * FROM pg_ls_waldir()").close()))
          .isEqualTo("42501");
      assertThat(sqlState(() -> statement.execute("CHECKPOINT"))).isEqualTo("42501");
      assertThat(sqlState(() -> statement.executeQuery("SELECT * FROM maintenance_run").close()))
          .isEqualTo("42501");
      assertThat(sqlState(() -> statement.execute("UPDATE maintenance_run SET beat = beat + 1")))
          .isEqualTo("42501");
      assertThat(
              sqlState(() ->
                  statement
                      .executeQuery("SELECT pg_read_binary_file('pg_wal/" + segment + "')")
                      .close()))
          .isEqualTo("42501");
    }
  }

  // Lápide do banco principal

  @Test
  void mainTombstoneTableHasNoTenantNoRlsAndOnlyTheWorkerReadsAndInserts() throws Exception {
    try (Connection admin = main.admin();
        Statement statement = admin.createStatement()) {
      List<String> columns = new ArrayList<>();
      try (ResultSet result =
          statement.executeQuery(
              "SELECT column_name || ' ' || data_type FROM information_schema.columns"
                  + " WHERE table_schema = 'public' AND table_name = 'signer_key_tombstone'"
                  + " ORDER BY ordinal_position")) {
        while (result.next()) {
          columns.add(result.getString(1));
        }
      }
      assertThat(columns)
          .containsExactly("key_ref uuid", "destroyed_at timestamp with time zone", "reason text");
      try (ResultSet result =
          statement.executeQuery(
              "SELECT relrowsecurity, relforcerowsecurity FROM pg_class"
                  + " WHERE oid = 'public.signer_key_tombstone'::regclass")) {
        assertThat(result.next()).isTrue();
        assertThat(result.getBoolean(1)).isFalse();
        assertThat(result.getBoolean(2)).isFalse();
      }
      Set<String> grants = new TreeSet<>();
      try (ResultSet result =
          statement.executeQuery(
              "SELECT grantee.rolname, acl.privilege_type FROM pg_class c"
                  + " CROSS JOIN LATERAL aclexplode(c.relacl) acl"
                  + " JOIN pg_roles grantee ON grantee.oid = acl.grantee"
                  + " WHERE c.oid = 'public.signer_key_tombstone'::regclass"
                  + " AND acl.grantee <> c.relowner")) {
        while (result.next()) {
          grants.add(result.getString(1) + " " + result.getString(2));
        }
      }
      assertThat(grants).containsExactly("app_worker INSERT", "app_worker SELECT");
    }
    for (String role : List.of("app_api", "app_seal", "app_validator")) {
      try (Connection connection = main.connectAs(role);
          Statement statement = connection.createStatement()) {
        assertThat(sqlState(() -> statement.executeQuery("SELECT * FROM signer_key_tombstone")))
            .as(role)
            .isEqualTo("42501");
      }
    }
    try (Connection worker = main.connectAs("app_worker");
        Statement statement = worker.createStatement()) {
      assertThat(
              sqlState(() ->
                  statement.execute(
                      "INSERT INTO signer_key_tombstone VALUES (gen_random_uuid(), now(), 'other')")))
          .isEqualTo("23514");
      assertThat(sqlState(() -> statement.execute("DELETE FROM signer_key_tombstone")))
          .isEqualTo("42501");
      assertThat(
              sqlState(() -> statement.execute("UPDATE signer_key_tombstone SET reason = reason")))
          .isEqualTo("42501");
    }
  }

  // Lápides só por inserção

  @Test
  void tombstoneLogAcceptsInsertsAndRefusesUpdateDeleteAndTruncateEvenForTheAdmin()
      throws Exception {
    UUID keyRef = UUID.randomUUID();
    try (Connection app = keystore.app();
        PreparedStatement insert =
            app.prepareStatement(
                "INSERT INTO tombstone_log (key_ref, destroyed_at, reason) VALUES (?, ?, ?)")) {
      insert.setObject(1, keyRef);
      insert.setTimestamp(2, Timestamp.from(Instant.parse("2026-12-12T10:00:00Z")));
      insert.setString(3, "retention");
      insert.executeUpdate();
    }

    for (String role : List.of("admin", "ks_migrator")) {
      try (Connection connection =
              role.equals("admin") ? keystore.admin() : keystore.connectAs(role);
          Statement statement = connection.createStatement()) {
        assertThat(sqlState(() -> statement.execute("UPDATE tombstone_log SET reason = 'changed'")))
            .as(role + " update")
            .isEqualTo("42501");
        assertThat(sqlState(() -> statement.execute("DELETE FROM tombstone_log")))
            .as(role + " delete")
            .isEqualTo("42501");
        assertThat(sqlState(() -> statement.execute("TRUNCATE tombstone_log")))
            .as(role + " truncate")
            .isEqualTo("42501");
      }
    }
    try (Connection admin = keystore.admin();
        Statement statement = admin.createStatement();
        ResultSet result =
            statement.executeQuery(
                "SELECT reason FROM tombstone_log WHERE key_ref = '" + keyRef + "'")) {
      assertThat(result.next()).isTrue();
      assertThat(result.getString(1)).isEqualTo("retention");
    }
  }

  // Separação entre os dois bancos

  @Test
  void rolesOfOneDatabaseDoNotExistInTheOther() throws Exception {
    assertThat(roles(keystore.admin())).doesNotContainAnyElementsOf(MAIN_ROLES);
    assertThat(roles(keystore.admin())).containsAll(KEYSTORE_ROLES);
    assertThat(roles(main.admin())).doesNotContainAnyElementsOf(KEYSTORE_ROLES);
    assertThat(roles(main.admin())).containsAll(MAIN_ROLES);
  }

  @ParameterizedTest
  @ValueSource(strings = {"app_api", "app_worker", "app_validator"})
  void mainRuntimeCredentialsDoNotOpenTheKeystore(String role) throws Exception {
    String password = main.passwordOf(role);
    try (Connection works = main.connectAs(role)) {
      assertThat(works.isValid(2)).isTrue();
    }

    assertThatThrownBy(() -> DriverManager.getConnection(keystore.jdbcUrl(), role, password))
        .isInstanceOf(SQLException.class);
  }

  @Test
  void keystoreRuntimeCredentialsDoNotOpenTheMainDatabase() throws Exception {
    String password = keystore.passwordOf("ks_app");
    try (Connection works = keystore.app()) {
      assertThat(works.isValid(2)).isTrue();
    }

    assertThatThrownBy(() -> DriverManager.getConnection(MAIN.getJdbcUrl(), "ks_app", password))
        .isInstanceOf(SQLException.class);
  }

  @Test
  void noTableOfOneDatabaseAppearsInTheOther() throws Exception {
    Set<String> keystoreTables = tables(keystore.admin());
    Set<String> mainTables = tables(main.admin());

    assertThat(keystoreTables).containsAll(COLUMNS.keySet());
    assertThat(mainTables).doesNotContainAnyElementsOf(COLUMNS.keySet());
    Set<String> shared = new TreeSet<>(keystoreTables);
    shared.retainAll(mainTables);
    assertThat(shared).containsExactly("flyway_schema_history");
  }

  @Test
  void flywayHistoryOfTheKeystoreIsItsOwn() throws Exception {
    assertThat(history(keystore.admin()))
        .containsExactlyInAnyOrder(
            "1 keystore",
            "2 destroy signer key",
            "3 rewrite role",
            "4 secret column statistics",
            "5 rewrite rounds and runtime timeouts",
            "6 signer key hash partitions",
            "7 secret statistics without partition locks",
            "8 wal cycle",
            "9 wal cycle grants check",
            "10 maintenance run database time",
            "12 runtime role timeouts");
    assertThat(history(main.admin())).noneMatch(entry -> entry.contains("keystore"));
  }

  // Apoio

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

  private static void insertKek(Connection connection, int version) throws SQLException {
    try (PreparedStatement statement =
        connection.prepareStatement(
            "INSERT INTO kek (version, wrapped_data_key, created_at) VALUES (?, ?, ?)")) {
      statement.setInt(1, version);
      statement.setBytes(2, new byte[60]);
      statement.setTimestamp(3, Timestamp.from(Instant.parse("2026-12-12T10:00:00Z")));
      statement.executeUpdate();
    }
  }

  private static void insertSignerKey(
      Connection connection, UUID keyRef, UUID account, String environment, byte[] wrapped)
      throws SQLException {
    try (PreparedStatement statement =
        connection.prepareStatement(
            "INSERT INTO signer_key"
                + " (key_ref, account_id, environment, wrapped_key, kek_version, created_at)"
                + " VALUES (?, ?, ?, ?, 1, ?)")) {
      statement.setObject(1, keyRef);
      statement.setObject(2, account);
      statement.setString(3, environment);
      statement.setBytes(4, wrapped);
      statement.setTimestamp(5, Timestamp.from(Instant.parse("2026-12-12T10:00:00Z")));
      statement.executeUpdate();
    }
  }

  private static void insertSignerKey(
      Connection connection,
      UUID keyRef,
      UUID account,
      String environment,
      byte[] wrapped,
      int kekVersion)
      throws SQLException {
    try (PreparedStatement statement =
        connection.prepareStatement(
            "INSERT INTO signer_key"
                + " (key_ref, account_id, environment, wrapped_key, kek_version, created_at)"
                + " VALUES (?, ?, ?, ?, ?, ?)")) {
      statement.setObject(1, keyRef);
      statement.setObject(2, account);
      statement.setString(3, environment);
      statement.setBytes(4, wrapped);
      statement.setInt(5, kekVersion);
      statement.setTimestamp(6, Timestamp.from(Instant.parse("2026-12-12T10:00:00Z")));
      statement.executeUpdate();
    }
  }

  private static Set<String> roles(Connection connection) throws SQLException {
    return strings(connection, "SELECT rolname FROM pg_roles");
  }

  private static Set<String> tables(Connection connection) throws SQLException {
    return strings(connection, "SELECT tablename FROM pg_tables WHERE schemaname = 'public'");
  }

  private static List<String> history(Connection connection) throws SQLException {
    return new ArrayList<>(
        strings(
            connection,
            "SELECT version || ' ' || description FROM flyway_schema_history"
                + " WHERE version IS NOT NULL"));
  }

  private static Set<String> strings(Connection connection, String sql) throws SQLException {
    Set<String> values = new TreeSet<>();
    try (connection;
        Statement statement = connection.createStatement();
        ResultSet result = statement.executeQuery(sql)) {
      while (result.next()) {
        values.add(result.getString(1));
      }
    }
    return values;
  }
}
