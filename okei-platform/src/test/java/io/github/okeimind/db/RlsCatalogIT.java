package io.github.okeimind.db;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Confere no catálogo do PostgreSQL as regras de isolamento: RLS forçado em toda tabela com {@code
 * account_id}, papéis sem privilégio de contornar a RLS e dono das tabelas.
 *
 * <p>Toda migração que cria tabela de tenant precisa manter este teste verde.
 */
@Testcontainers
class RlsCatalogIT {

  private static final List<String> RUNTIME_ROLES =
      List.of("app_api", "app_worker", "app_seal", "app_validator");
  private static final String MIGRATOR = "app_migrator";
  private static final String BOOTSTRAP = "app_bootstrap";
  private static final String TENANT_CONTEXT_FUNCTION =
      "public.open_tenant_context(text, text, uuid, uuid)";

  @Container private static final PostgreSQLContainer POSTGRES = MigratedPostgres.newContainer();

  private static MigratedPostgres database;

  @BeforeAll
  static void migrate() {
    database = MigratedPostgres.migrate(POSTGRES);
  }

  // Catálogo de tabelas

  /** Tabelas fora dos schemas do sistema com coluna account_id e sem RLS ligado e forçado. */
  static List<String> tenantTablesWithoutForcedRls(Connection connection) throws SQLException {
    return strings(
        connection,
        """
        SELECT n.nspname || '.' || c.relname
          FROM pg_catalog.pg_class c
          JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
          JOIN pg_catalog.pg_attribute a
            ON a.attrelid = c.oid AND a.attname = 'account_id'
           AND a.attnum > 0 AND NOT a.attisdropped
         WHERE c.relkind IN ('r', 'p')
           AND n.nspname NOT IN ('pg_catalog', 'information_schema')
           AND n.nspname NOT LIKE 'pg\\_toast%'
           AND NOT (c.relrowsecurity AND c.relforcerowsecurity)
         ORDER BY 1
        """);
  }

  /** Relações (tabela, visão, sequência) cujo dono é um papel de runtime. */
  static List<String> relationsOwnedByRuntimeRoles(Connection connection) throws SQLException {
    try (PreparedStatement statement =
        connection.prepareStatement(
            """
            SELECT r.rolname || ' ' || n.nspname || '.' || c.relname
              FROM pg_catalog.pg_class c
              JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
              JOIN pg_catalog.pg_roles r ON r.oid = c.relowner
             WHERE c.relkind IN ('r', 'p', 'v', 'm', 'f', 'S')
               AND r.rolname::text = ANY (?)
             ORDER BY 1
            """)) {
      statement.setArray(1, connection.createArrayOf("text", RUNTIME_ROLES.toArray()));
      return strings(statement);
    }
  }

  /**
   * Objetos da aplicação com dono inesperado: relações que não são do app_migrator (salvo o
   * histórico do Flyway) e funções que não são do app_migrator nem do app_bootstrap.
   */
  static List<String> objectsWithUnexpectedOwner(Connection connection) throws SQLException {
    return strings(
        connection,
        """
        SELECT r.rolname || ' ' || n.nspname || '.' || c.relname
          FROM pg_catalog.pg_class c
          JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
          JOIN pg_catalog.pg_roles r ON r.oid = c.relowner
         WHERE c.relkind IN ('r', 'p', 'v', 'm', 'f', 'S')
           AND n.nspname NOT IN ('pg_catalog', 'information_schema')
           AND n.nspname NOT LIKE 'pg\\_toast%'
           AND NOT (n.nspname = 'public' AND c.relname = 'flyway_schema_history')
           AND r.rolname <> 'app_migrator'
        UNION ALL
        SELECT r.rolname || ' ' || n.nspname || '.' || p.proname
          FROM pg_catalog.pg_proc p
          JOIN pg_catalog.pg_namespace n ON n.oid = p.pronamespace
          JOIN pg_catalog.pg_roles r ON r.oid = p.proowner
         WHERE n.nspname NOT IN ('pg_catalog', 'information_schema')
           AND r.rolname NOT IN ('app_migrator', 'app_bootstrap')
         ORDER BY 1
        """);
  }

  /**
   * Papéis de runtime e o app_migrator que são membros, direto ou por herança, de um papel
   * privilegiado: com SUPERUSER, BYPASSRLS, CREATEROLE, CREATEDB ou REPLICATION, o app_bootstrap, o
   * app_migrator ou dono de schema, relação ou função fora dos schemas do sistema. O membro
   * chegaria ao privilégio por SET ROLE.
   */
  static List<String> rolesThatReachPrivilegedRoles(Connection connection) throws SQLException {
    List<String> members = new ArrayList<>(RUNTIME_ROLES);
    members.add(MIGRATOR);
    try (PreparedStatement statement =
        connection.prepareStatement(
            """
            WITH application_owners AS (
              SELECT c.relowner AS owner
                FROM pg_catalog.pg_class c
                JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
               WHERE n.nspname NOT IN ('pg_catalog', 'information_schema')
                 AND n.nspname NOT LIKE 'pg\\_toast%'
              UNION
              SELECT p.proowner
                FROM pg_catalog.pg_proc p
                JOIN pg_catalog.pg_namespace n ON n.oid = p.pronamespace
               WHERE n.nspname NOT IN ('pg_catalog', 'information_schema')
              UNION
              SELECT n.nspowner
                FROM pg_catalog.pg_namespace n
               WHERE n.nspname NOT IN ('pg_catalog', 'information_schema')
                 AND n.nspname NOT LIKE 'pg\\_%'
            ),
            privileged AS (
              SELECT r.oid, r.rolname
                FROM pg_catalog.pg_roles r
               WHERE r.rolsuper OR r.rolbypassrls OR r.rolcreaterole OR r.rolcreatedb
                  OR r.rolreplication
                  OR r.rolname IN ('app_bootstrap', 'app_migrator')
                  OR r.oid IN (SELECT owner FROM application_owners)
            )
            SELECT member.rolname || ' -> ' || target.rolname
              FROM pg_catalog.pg_roles member
              JOIN privileged target ON target.oid <> member.oid
             WHERE member.rolname::text = ANY (?)
               AND pg_catalog.pg_has_role(member.oid, target.oid, 'MEMBER')
             ORDER BY 1
            """)) {
      statement.setArray(1, connection.createArrayOf("text", members.toArray()));
      return strings(statement);
    }
  }

  /** Valores por papel que voltariam numa conexão nova: variáveis app.* e row_security. */
  static List<String> roleSettingsThatAffectRowLevelSecurity(Connection connection)
      throws SQLException {
    return strings(
        connection,
        """
        SELECT r.rolname || ' ' || setting
          FROM pg_catalog.pg_db_role_setting d
          JOIN pg_catalog.pg_roles r ON r.oid = d.setrole,
               unnest(d.setconfig) AS setting
         WHERE r.rolname LIKE 'app\\_%'
           AND (setting LIKE 'app.%' OR setting LIKE 'row\\_security=%')
         ORDER BY 1
        """);
  }

  /** Papéis de runtime com TRUNCATE em tabela com account_id: a RLS não filtra TRUNCATE. */
  static List<String> runtimeRolesThatTruncateTenantTables(Connection connection)
      throws SQLException {
    try (PreparedStatement statement =
        connection.prepareStatement(
            """
            SELECT role_name || ' ' || n.nspname || '.' || c.relname
              FROM pg_catalog.pg_class c
              JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
              JOIN pg_catalog.pg_attribute a
                ON a.attrelid = c.oid AND a.attname = 'account_id'
               AND a.attnum > 0 AND NOT a.attisdropped,
                   unnest(?::text[]) AS role_name
             WHERE c.relkind IN ('r', 'p')
               AND n.nspname NOT IN ('pg_catalog', 'information_schema')
               AND pg_catalog.has_table_privilege(role_name, c.oid, 'TRUNCATE')
             ORDER BY 1
            """)) {
      statement.setArray(1, connection.createArrayOf("text", RUNTIME_ROLES.toArray()));
      return strings(statement);
    }
  }

  @Test
  void everyTableWithAccountIdHasForcedRowLevelSecurity() throws SQLException {
    try (Connection admin = database.admin()) {
      assertThat(tenantTablesWithoutForcedRls(admin)).isEmpty();
    }
  }

  @Test
  void catalogCheckPointsToTablesWithoutForcedRowLevelSecurity() throws SQLException {
    try (Connection admin = database.admin()) {
      admin.setAutoCommit(false);
      try (Statement statement = admin.createStatement()) {
        statement.execute("CREATE TABLE bait_without_rls (id uuid, account_id uuid)");
        statement.execute("CREATE TABLE bait_enabled_only (id uuid, account_id uuid)");
        statement.execute("ALTER TABLE bait_enabled_only ENABLE ROW LEVEL SECURITY");
        statement.execute("CREATE TABLE bait_forced (id uuid, account_id uuid)");
        statement.execute("ALTER TABLE bait_forced ENABLE ROW LEVEL SECURITY");
        statement.execute("ALTER TABLE bait_forced FORCE ROW LEVEL SECURITY");
        statement.execute("CREATE TABLE bait_without_account (id uuid)");

        assertThat(tenantTablesWithoutForcedRls(admin))
            .containsExactly("public.bait_enabled_only", "public.bait_without_rls");
      } finally {
        admin.rollback();
      }
    }
  }

  @Test
  void noTableIsOwnedByRuntimeRoles() throws SQLException {
    try (Connection admin = database.admin()) {
      assertThat(relationsOwnedByRuntimeRoles(admin)).isEmpty();
    }
  }

  @Test
  void applicationObjectsAreOwnedByTheMigratorOrTheBootstrapRole() throws SQLException {
    try (Connection admin = database.admin()) {
      assertThat(objectsWithUnexpectedOwner(admin)).isEmpty();
    }
  }

  @Test
  void ownershipChecksPointToObjectsWithTheWrongOwner() throws SQLException {
    try (Connection admin = database.admin()) {
      admin.setAutoCommit(false);
      try (Statement statement = admin.createStatement()) {
        statement.execute("CREATE TABLE bait_owned_by_api (id uuid)");
        statement.execute("ALTER TABLE bait_owned_by_api OWNER TO app_api");
        statement.execute("CREATE TABLE bait_owned_by_admin (id uuid)");
        statement.execute("CREATE SEQUENCE bait_sequence_of_admin");
        statement.execute(
            "CREATE FUNCTION bait_function_of_admin() RETURNS int LANGUAGE sql AS 'SELECT 1'");
        statement.execute("CREATE TABLE bait_owned_by_migrator (id uuid)");
        statement.execute("ALTER TABLE bait_owned_by_migrator OWNER TO app_migrator");

        String adminRole = POSTGRES.getUsername();
        assertThat(relationsOwnedByRuntimeRoles(admin))
            .containsExactly("app_api public.bait_owned_by_api");
        assertThat(objectsWithUnexpectedOwner(admin))
            .containsExactly(
                "app_api public.bait_owned_by_api",
                adminRole + " public.bait_function_of_admin",
                adminRole + " public.bait_owned_by_admin",
                adminRole + " public.bait_sequence_of_admin");
      } finally {
        admin.rollback();
      }
    }
  }

  @Test
  void runtimeRolesCannotTruncateTenantTables() throws SQLException {
    try (Connection admin = database.admin()) {
      assertThat(runtimeRolesThatTruncateTenantTables(admin)).isEmpty();

      admin.setAutoCommit(false);
      try (Statement statement = admin.createStatement()) {
        statement.execute("CREATE TABLE bait_truncatable (id uuid, account_id uuid)");
        statement.execute("GRANT SELECT, TRUNCATE ON bait_truncatable TO app_worker");

        assertThat(runtimeRolesThatTruncateTenantTables(admin))
            .containsExactly("app_worker public.bait_truncatable");
      } finally {
        admin.rollback();
      }
    }
  }

  @Test
  void migrationsAfterTheBaselineCreateObjectsOwnedByTheMigrator() throws SQLException {
    try (Connection admin = database.admin();
        Statement statement = admin.createStatement()) {
      statement.execute("CREATE DATABASE okei_owner_pattern");
    }
    String url = MigratedPostgres.jdbcUrlOf(POSTGRES, "okei_owner_pattern");

    MigratedPostgres.migrate(url, POSTGRES, "classpath:db/owner-pattern");

    try (Connection probe =
        DriverManager.getConnection(url, POSTGRES.getUsername(), POSTGRES.getPassword())) {
      assertThat(
              strings(
                  probe,
                  "SELECT version || ' ' || success FROM flyway_schema_history ORDER BY"
                      + " installed_rank"))
          .containsExactly("1 true", "2 true", "3 true", "4 true", "1000 true");
      assertThat(
              strings(
                  probe,
                  "SELECT r.rolname FROM pg_catalog.pg_class c"
                      + " JOIN pg_catalog.pg_roles r ON r.oid = c.relowner"
                      + " WHERE c.oid = 'public.owner_pattern_probe'::regclass"))
          .containsExactly(MIGRATOR);
      assertThat(objectsWithUnexpectedOwner(probe)).isEmpty();
      assertThat(tenantTablesWithoutForcedRls(probe)).isEmpty();
      assertThat(
              strings(
                  probe,
                  "SELECT has_function_privilege('app_api',"
                      + " 'public.owner_pattern_probe_count()', 'EXECUTE')::text"))
          .as("função nova nasce sem EXECUTE para PUBLIC")
          .containsExactly("false");
    }
  }

  // Papéis

  @ParameterizedTest
  @ValueSource(strings = {"app_api", "app_worker", "app_seal", "app_validator", "app_migrator"})
  void loginRolesCannotBypassRowLevelSecurityNorAdministerTheCluster(String role)
      throws SQLException {
    RoleAttributes attributes = roles().get(role);

    assertThat(attributes).isNotNull();
    assertThat(attributes.canLogin()).isTrue();
    assertThat(attributes.bypassRls()).isFalse();
    assertThat(attributes.superuser()).isFalse();
    assertThat(attributes.createRole()).isFalse();
    assertThat(attributes.createDb()).isFalse();
    assertThat(attributes.replication()).isFalse();
  }

  @Test
  void bootstrapRoleCannotLoginAndIsTheOnlyOneThatBypassesRowLevelSecurity() throws SQLException {
    Map<String, RoleAttributes> roles = roles();

    assertThat(roles.keySet())
        .containsExactlyInAnyOrder(
            "app_api", "app_worker", "app_seal", "app_validator", MIGRATOR, BOOTSTRAP);
    assertThat(roles.get(BOOTSTRAP).canLogin()).isFalse();
    assertThat(roles.get(BOOTSTRAP).bypassRls()).isTrue();
    assertThat(roles.get(BOOTSTRAP).superuser()).isFalse();
    assertThat(
            roles.entrySet().stream()
                .filter(entry -> entry.getValue().bypassRls())
                .map(Map.Entry::getKey))
        .containsExactly(BOOTSTRAP);
    assertThat(
            roles.entrySet().stream()
                .filter(entry -> entry.getValue().canLogin() && entry.getValue().bypassRls()))
        .isEmpty();
  }

  @Test
  void runtimeRolesAndTheMigratorAreNotMembersOfPrivilegedRoles() throws SQLException {
    try (Connection admin = database.admin()) {
      assertThat(rolesThatReachPrivilegedRoles(admin)).isEmpty();
    }
  }

  @Test
  void membershipCheckPointsToPrivilegedRolesReachedByMembership() throws SQLException {
    try (Connection admin = database.admin()) {
      admin.setAutoCommit(false);
      try (Statement statement = admin.createStatement()) {
        statement.execute("GRANT app_bootstrap TO app_api");
        statement.execute("GRANT app_migrator TO app_seal");
        statement.execute("GRANT app_bootstrap TO app_migrator");
        // Superusuário: o administrador do contêiner.
        statement.execute("GRANT " + POSTGRES.getUsername() + " TO app_validator");
        // BYPASSRLS fora do prefixo app_, alcançado por um papel intermediário sem atributo.
        statement.execute("CREATE ROLE bait_bypass NOLOGIN BYPASSRLS");
        statement.execute("CREATE ROLE bait_group NOLOGIN");
        statement.execute("GRANT bait_bypass TO bait_group");
        statement.execute("GRANT bait_group TO app_worker");
        // Dono de objeto da aplicação, sem atributo nenhum.
        statement.execute("CREATE ROLE bait_owner NOLOGIN");
        statement.execute("CREATE TABLE bait_owned_table (id uuid)");
        statement.execute("ALTER TABLE bait_owned_table OWNER TO bait_owner");
        statement.execute("GRANT bait_owner TO app_api");

        // A checagem segue a herança: app_seal chega ao app_bootstrap pelo app_migrator,
        // app_worker chega ao bait_bypass pelo bait_group, e app_validator, pelo administrador
        // dono do banco, chega ao pg_database_owner, dono do schema public.
        assertThat(rolesThatReachPrivilegedRoles(admin))
            .containsExactly(
                "app_api -> app_bootstrap",
                "app_api -> bait_owner",
                "app_migrator -> app_bootstrap",
                "app_seal -> app_bootstrap",
                "app_seal -> app_migrator",
                "app_validator -> " + POSTGRES.getUsername(),
                "app_validator -> pg_database_owner",
                "app_worker -> bait_bypass");
      } finally {
        admin.rollback();
      }
    }
  }

  @Test
  void rolesHaveNoStoredTenantVariablesNorRowSecuritySetting() throws SQLException {
    try (Connection admin = database.admin()) {
      assertThat(roleSettingsThatAffectRowLevelSecurity(admin)).isEmpty();

      admin.setAutoCommit(false);
      try (Statement statement = admin.createStatement()) {
        statement.execute("ALTER ROLE app_api SET app.scope = 'org'");
        statement.execute("ALTER ROLE app_worker SET row_security = off");

        assertThat(roleSettingsThatAffectRowLevelSecurity(admin))
            .containsExactly("app_api app.scope=org", "app_worker row_security=off");
      } finally {
        admin.rollback();
      }
    }
  }

  /**
   * Muda o estado do cluster (papel app_api) durante o teste e o restaura no fim. Os testes desta
   * classe rodam em sequência, que é o padrão do JUnit.
   */
  @Test
  void migrationAppliesToASecondDatabaseOfTheSameClusterAndRestoresRoleAttributes()
      throws SQLException {
    try (Connection admin = database.admin();
        Statement statement = admin.createStatement()) {
      statement.execute("CREATE DATABASE okei_second");
      statement.execute("ALTER ROLE app_api BYPASSRLS");
    }
    String secondUrl = MigratedPostgres.jdbcUrlOf(POSTGRES, "okei_second");

    try {
      MigratedPostgres.migrate(secondUrl, POSTGRES);

      assertThat(roles().get("app_api").bypassRls()).isFalse();
      try (Connection second =
          DriverManager.getConnection(secondUrl, POSTGRES.getUsername(), POSTGRES.getPassword())) {
        assertThat(
                strings(
                    second,
                    "SELECT p.oid::regprocedure::text FROM pg_catalog.pg_proc p"
                        + " WHERE p.proname = 'open_tenant_context'"))
            .containsExactly("open_tenant_context(text,text,uuid,uuid)");
        assertThat(tenantTablesWithoutForcedRls(second)).isEmpty();
      }
    } finally {
      try (Connection admin = database.admin();
          Statement statement = admin.createStatement()) {
        statement.execute("ALTER ROLE app_api NOBYPASSRLS");
      }
    }
  }

  // Função de contexto

  @Test
  void tenantContextFunctionIsSecurityInvokerOwnedByTheMigrator() throws SQLException {
    try (Connection admin = database.admin()) {
      assertThat(
              strings(
                  admin,
                  "SELECT p.prosecdef::text || ' ' || r.rolname FROM pg_catalog.pg_proc p"
                      + " JOIN pg_catalog.pg_roles r ON r.oid = p.proowner"
                      + " WHERE p.oid = '"
                      + TENANT_CONTEXT_FUNCTION
                      + "'::regprocedure"))
          .containsExactly("false " + MIGRATOR);
    }
  }

  @Test
  void onlyTenantRuntimeRolesExecuteTheTenantContextFunction() throws SQLException {
    try (Connection admin = database.admin()) {
      assertThat(canExecute(admin, "app_api")).isTrue();
      assertThat(canExecute(admin, "app_worker")).isTrue();
      assertThat(canExecute(admin, "app_seal")).isTrue();
      assertThat(canExecute(admin, "app_validator")).isFalse();
      assertThat(
              strings(
                  admin,
                  "SELECT a.privilege_type FROM pg_catalog.pg_proc p,"
                      + " aclexplode(p.proacl) a"
                      + " WHERE p.oid = '"
                      + TENANT_CONTEXT_FUNCTION
                      + "'::regprocedure AND a.grantee = 0"))
          .isEmpty();
    }
  }

  private static boolean canExecute(Connection connection, String role) throws SQLException {
    try (PreparedStatement statement =
        connection.prepareStatement("SELECT has_function_privilege(?, ?, 'EXECUTE')")) {
      statement.setString(1, role);
      statement.setString(2, TENANT_CONTEXT_FUNCTION);
      try (ResultSet result = statement.executeQuery()) {
        result.next();
        return result.getBoolean(1);
      }
    }
  }

  private record RoleAttributes(
      boolean canLogin,
      boolean bypassRls,
      boolean superuser,
      boolean createRole,
      boolean createDb,
      boolean replication) {}

  private static Map<String, RoleAttributes> roles() throws SQLException {
    Map<String, RoleAttributes> roles = new TreeMap<>();
    try (Connection admin = database.admin();
        Statement statement = admin.createStatement();
        ResultSet result =
            statement.executeQuery(
                """
                SELECT rolname, rolcanlogin, rolbypassrls, rolsuper, rolcreaterole,
                       rolcreatedb, rolreplication
                  FROM pg_catalog.pg_roles
                 WHERE rolname LIKE 'app\\_%'
                """)) {
      while (result.next()) {
        roles.put(
            result.getString(1),
            new RoleAttributes(
                result.getBoolean(2),
                result.getBoolean(3),
                result.getBoolean(4),
                result.getBoolean(5),
                result.getBoolean(6),
                result.getBoolean(7)));
      }
    }
    return roles;
  }

  private static List<String> strings(Connection connection, String sql) throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      return strings(statement);
    }
  }

  private static List<String> strings(PreparedStatement statement) throws SQLException {
    List<String> values = new ArrayList<>();
    try (ResultSet result = statement.executeQuery()) {
      while (result.next()) {
        values.add(result.getString(1));
      }
    }
    return values;
  }
}
