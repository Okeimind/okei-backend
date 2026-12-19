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
class KeystoreMigrationIT {

  @Container private static final PostgreSQLContainer KEYSTORE = KeystorePostgres.newContainer();

  @Container private static final PostgreSQLContainer MAIN = MigratedPostgres.newContainer();

  private static KeystorePostgres keystore;
  private static MigratedPostgres main;

  /** Tabela, coluna e tipo, na ordem das colunas. Lista fixa. */
  private static final Map<String, List<String>> COLUMNS =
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
          List.of("task text", "succeeded_at timestamp with time zone"));

  /**
   * Grants de quem não é dono, por tabela. Matriz fixa: o ks_app não tem UPDATE em nada nem DELETE
   * na signer_key (a chave sai só pela função de destruição), e o ks_maintainer tem só MAINTAIN na
   * signer_key.
   */
  private static final Set<String> GRANTS =
      Set.of(
          "ks_app kek INSERT",
          "ks_app kek SELECT",
          "ks_app signer_key INSERT",
          "ks_app signer_key SELECT",
          "ks_app tombstone_log INSERT",
          "ks_app tombstone_log SELECT",
          "ks_maintainer maintenance_run INSERT",
          "ks_maintainer maintenance_run SELECT",
          "ks_maintainer maintenance_run UPDATE",
          "ks_maintainer signer_key MAINTAIN");

  /** Funções do keystore e quem as executa. Lista fixa. */
  private static final Set<String> FUNCTION_GRANTS =
      Set.of("destroy_signer_key ks_app EXECUTE", "secret_column_statistics ks_maintainer EXECUTE");

  /** Colunas de material secreto do keystore, fora das estatísticas do planejador. Lista fixa. */
  private static final Set<String> SECRET_COLUMNS =
      Set.of("kek.wrapped_data_key", "signer_key.wrapped_key");

  private static final List<String> KEYSTORE_ROLES =
      List.of("ks_migrator", "ks_app", "ks_maintainer");

  private static final List<String> MAIN_ROLES =
      List.of(
          "app_migrator", "app_api", "app_worker", "app_seal", "app_validator", "app_bootstrap");

  @BeforeAll
  static void migrate() {
    keystore = KeystorePostgres.migrate(KEYSTORE);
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

  @Test
  void maintainerHasOnlyMaintainOnSignerKeyOnAServerThatSupportsIt() throws Exception {
    try (Connection admin = keystore.admin();
        Statement statement = admin.createStatement();
        ResultSet result =
            statement.executeQuery(
                "SELECT current_setting('server_version_num')::int,"
                    + " has_table_privilege('ks_maintainer', 'signer_key', 'MAINTAIN'),"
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
      assertThat(sqlState(() -> statement.execute("VACUUM (FULL) public.signer_key")))
          .isEqualTo("no error");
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
                    + " WHERE c.relkind = 'r' AND a.attnum > 0 AND NOT a.attisdropped"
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

  @Test
  void analyzeLeavesNoStatisticsRowForASecretColumn() throws Exception {
    try (Connection app = keystore.app()) {
      insertKek(app, 77);
      for (int i = 0; i < 120; i++) {
        insertSignerKey(
            app, UUID.randomUUID(), UUID.randomUUID(), "production", randomBytes(60), 77);
      }
    }
    keystore.executeAsAdmin("ANALYZE public.signer_key");
    keystore.executeAsAdmin("ANALYZE public.kek");

    try (Connection admin = keystore.admin()) {
      assertThat(secretStatisticsRows(admin)).isZero();
      assertThat(statisticsRows(admin, "signer_key", "key_ref")).as("controle").isPositive();
    }
    try (Connection maintainer = keystore.connectAs("ks_maintainer");
        Statement statement = maintainer.createStatement();
        ResultSet result = statement.executeQuery("SELECT public.secret_column_statistics()")) {
      result.next();
      assertThat(result.getInt(1)).isZero();
    }
  }

  @Test
  void migrationClearsStatisticsGatheredBeforeIt() throws Exception {
    String database = "okei_keystore_statistics";
    keystore.executeAsAdmin("CREATE DATABASE " + database);
    String url = keystore.jdbcUrl().replace("/" + KeystorePostgres.DATABASE, "/" + database);
    org.flywaydb.core.Flyway.configure()
        .dataSource(url, KEYSTORE.getUsername(), KEYSTORE.getPassword())
        .locations("classpath:db/keystore")
        .target("3")
        .load()
        .migrate();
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

    org.flywaydb.core.Flyway.configure()
        .dataSource(url, KEYSTORE.getUsername(), KEYSTORE.getPassword())
        .locations("classpath:db/keystore")
        .load()
        .migrate();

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
        assertThat(result.getString(1)).isEqualTo("1min");
      }
      try (ResultSet result = statement.executeQuery("SHOW statement_timeout")) {
        result.next();
        assertThat(result.getString(1)).isEqualTo("30s");
      }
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
        .containsExactly(
            "1 keystore",
            "2 destroy signer key",
            "3 rewrite role",
            "4 secret column statistics",
            "5 rewrite rounds and runtime timeouts");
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
