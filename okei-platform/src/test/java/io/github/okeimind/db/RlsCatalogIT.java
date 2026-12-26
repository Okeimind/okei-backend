package io.github.okeimind.db;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Confere no catálogo do PostgreSQL as regras de isolamento: RLS forçado e política única com a
 * expressão do padrão em toda tabela de tenant, grants dos papéis de runtime, chaves do trio
 * coerente, papéis sem privilégio de contornar a RLS e dono das tabelas.
 *
 * <p>Toda migração que cria tabela de tenant precisa manter este teste verde.
 */
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RlsCatalogIT {

  private static final List<String> RUNTIME_ROLES =
      List.of("app_api", "app_worker", "app_seal", "app_validator");

  /** Login da ferramenta de operação (perfil ops), sem BYPASSRLS, ao lado dos papéis de runtime. */
  private static final String OPS = "app_ops";

  /**
   * Papéis de login da aplicação que nunca são donos, nunca esvaziam tabela de tenant, nunca mudam
   * coluna de tenant e nunca chegam a papel privilegiado: os de runtime e o {@code app_ops}.
   */
  private static final List<String> APPLICATION_LOGIN_ROLES =
      List.of("app_api", "app_worker", "app_seal", "app_validator", OPS);

  private static final String MIGRATOR = "app_migrator";
  private static final String BOOTSTRAP = "app_bootstrap";
  private static final String QUEUE = "app_queue";
  private static final String TENANT_CONTEXT_FUNCTION =
      "public.open_tenant_context(text, text, uuid, uuid)";

  /**
   * Tabela de tenant: tabela com a coluna organization_id ou account_id, fora dos schemas do
   * sistema, mais organization e account por nome. A consulta abre a CTE {@code tenant}.
   */
  static final String TENANT_TABLES_SQL =
      """
      WITH tenant AS (
        SELECT c.oid, n.nspname || '.' || c.relname AS name,
               c.relrowsecurity, c.relforcerowsecurity
          FROM pg_catalog.pg_class c
          JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
         WHERE c.relkind IN ('r', 'p')
           AND n.nspname NOT IN ('pg_catalog', 'information_schema')
           AND n.nspname NOT LIKE 'pg\\_toast%'
           AND (EXISTS (SELECT 1 FROM pg_catalog.pg_attribute a
                         WHERE a.attrelid = c.oid
                           AND a.attname IN ('organization_id', 'account_id')
                           AND a.attnum > 0 AND NOT a.attisdropped)
                OR (n.nspname = 'public' AND c.relname IN ('organization', 'account')))
      )
      """;

  /**
   * Tabelas de tenant esperadas e a variante da política de cada uma. Lista fixa: quem cria tabela
   * de tenant acrescenta a linha aqui.
   */
  static final Map<String, PolicyVariant> TENANT_TABLES =
      Map.ofEntries(
          Map.entry("public.organization", PolicyVariant.ORGANIZATION),
          Map.entry("public.account", PolicyVariant.ACCOUNT),
          Map.entry("public.job", PolicyVariant.STANDARD),
          Map.entry("public.api_credential", PolicyVariant.STANDARD),
          Map.entry("public.file", PolicyVariant.STANDARD),
          Map.entry("public.envelope", PolicyVariant.STANDARD),
          Map.entry("public.document", PolicyVariant.STANDARD),
          Map.entry("public.signer", PolicyVariant.STANDARD),
          Map.entry("public.signature_field", PolicyVariant.STANDARD),
          Map.entry("public.signing_link", PolicyVariant.STANDARD),
          Map.entry("public.signing_session", PolicyVariant.STANDARD),
          Map.entry("public.audit_chain", PolicyVariant.STANDARD),
          Map.entry("public.audit_event", PolicyVariant.STANDARD),
          Map.entry("public.idempotency_record", PolicyVariant.STANDARD),
          Map.entry("public.outbox_event", PolicyVariant.STANDARD),
          Map.entry("public.notification", PolicyVariant.STANDARD));

  /** Tabelas de tenant com account_id, todas com a chave composta para account. Lista fixa. */
  private static final List<String> TENANT_TABLES_WITH_ACCOUNT_ID =
      List.of(
          "public.api_credential",
          "public.audit_chain",
          "public.audit_event",
          "public.document",
          "public.envelope",
          "public.file",
          "public.idempotency_record",
          "public.job",
          "public.notification",
          "public.outbox_event",
          "public.signature_field",
          "public.signer",
          "public.signing_link",
          "public.signing_session");

  /**
   * Tabelas de tenant com linha de organização: account_id aceita nulo, e a linha com conta nula só
   * aparece no escopo org. Lista fixa no teste, nunca derivada da migração.
   */
  private static final List<String> TENANT_TABLES_WITH_ORGANIZATION_ROWS =
      List.of(
          "public.api_credential",
          "public.audit_chain",
          "public.audit_event",
          "public.idempotency_record");

  /**
   * Privilégios esperados dos papéis de runtime em organization e account: só leitura, e o
   * app_validator fora. Quem der escrita a um papel nessas tabelas atualiza esta matriz.
   */
  private static final List<String> ORGANIZATION_AND_ACCOUNT_GRANTS =
      List.of(
          "app_api public.account SELECT",
          "app_api public.organization SELECT",
          "app_seal public.account SELECT",
          "app_seal public.organization SELECT",
          "app_worker public.account SELECT",
          "app_worker public.organization SELECT");

  /**
   * Privilégios esperados dos papéis de runtime em idempotency_record: a API lê, grava e apaga o
   * registro vencido, sem UPDATE; o worker lê e apaga; app_seal e app_validator ficam sem acesso.
   */
  private static final List<String> IDEMPOTENCY_RECORD_GRANTS =
      List.of(
          "app_api public.idempotency_record DELETE",
          "app_api public.idempotency_record INSERT",
          "app_api public.idempotency_record SELECT",
          "app_worker public.idempotency_record DELETE",
          "app_worker public.idempotency_record SELECT");

  /**
   * Privilégios esperados dos papéis de runtime em rate_limit_bucket, a tabela sem tenant dos
   * baldes do limite: só a API lê, cria, atualiza e apaga; app_worker, app_seal e app_validator
   * ficam sem acesso.
   */
  private static final List<String> RATE_LIMIT_BUCKET_GRANTS =
      List.of(
          "app_api public.rate_limit_bucket DELETE",
          "app_api public.rate_limit_bucket INSERT",
          "app_api public.rate_limit_bucket SELECT",
          "app_api public.rate_limit_bucket UPDATE");

  /**
   * Privilégios esperados dos papéis de runtime em control_run, a tabela sem tenant das últimas
   * conclusões dos controles periódicos: só o app_worker, com INSERT e UPDATE por coluna, nunca do
   * instante (o ControlRunSchemaIT confere as colunas).
   */
  private static final List<String> CONTROL_RUN_GRANTS =
      List.of(
          "app_worker public.control_run INSERT",
          "app_worker public.control_run SELECT",
          "app_worker public.control_run UPDATE");

  /**
   * Privilégios esperados dos papéis de runtime em outbox_event: os três papéis que gravam trilha
   * leem e inserem, sem UPDATE, DELETE nem TRUNCATE; o app_validator fica sem acesso.
   */
  private static final List<String> OUTBOX_EVENT_GRANTS =
      List.of(
          "app_api public.outbox_event INSERT",
          "app_api public.outbox_event SELECT",
          "app_seal public.outbox_event INSERT",
          "app_seal public.outbox_event SELECT",
          "app_worker public.outbox_event INSERT",
          "app_worker public.outbox_event SELECT");

  /**
   * Privilégios esperados dos papéis de runtime em notification: o app_worker só insere e o app_api
   * só lê, os dois por coluna (o NotificationSchemaIT confere as colunas).
   */
  private static final List<String> NOTIFICATION_GRANTS =
      List.of("app_api public.notification SELECT", "app_worker public.notification INSERT");

  /**
   * Privilégios esperados dos papéis de runtime nas tabelas da âncora, sem dado de tenant: o
   * app_worker, papel do job de checkpoint, lê e insere checkpoints, folhas e paradas e só lê os
   * reconhecimentos. Nenhum papel de runtime altera, apaga, esvazia nem reconhece uma parada.
   */
  private static final List<String> ANCHOR_GRANTS =
      List.of(
          "app_worker public.audit_anchor_halt INSERT",
          "app_worker public.audit_anchor_halt SELECT",
          "app_worker public.audit_anchor_halt_ack SELECT",
          "app_worker public.audit_checkpoint INSERT",
          "app_worker public.audit_checkpoint SELECT",
          "app_worker public.audit_checkpoint_leaf INSERT",
          "app_worker public.audit_checkpoint_leaf SELECT");

  private static final String[] ANCHOR_TABLES = {
    "public.audit_checkpoint",
    "public.audit_checkpoint_leaf",
    "public.audit_anchor_halt",
    "public.audit_anchor_halt_ack"
  };

  private static final List<String> TABLE_PRIVILEGES =
      List.of("SELECT", "INSERT", "UPDATE", "DELETE", "TRUNCATE", "REFERENCES", "TRIGGER");

  /** Expressão da política de cada variante, fixa no teste e nunca lida das migrações. */
  enum PolicyVariant {
    STANDARD(
        "organization_id uuid, account_id uuid, environment text",
        """
        NULLIF(current_setting('app.xact_id', true), '') = pg_current_xact_id_if_assigned()::text
        AND environment = NULLIF(current_setting('app.env', true), '')
        AND organization_id = NULLIF(current_setting('app.org_id', true), '')::uuid
        AND CASE NULLIF(current_setting('app.scope', true), '')
              WHEN 'org'     THEN true
              WHEN 'account' THEN account_id = NULLIF(current_setting('app.account_id', true), '')::uuid
              ELSE false
            END
        """),
    ACCOUNT(
        "id uuid, organization_id uuid, environment text",
        """
        NULLIF(current_setting('app.xact_id', true), '') = pg_current_xact_id_if_assigned()::text
        AND environment = NULLIF(current_setting('app.env', true), '')
        AND organization_id = NULLIF(current_setting('app.org_id', true), '')::uuid
        AND CASE NULLIF(current_setting('app.scope', true), '')
              WHEN 'org'     THEN true
              WHEN 'account' THEN id = NULLIF(current_setting('app.account_id', true), '')::uuid
              ELSE false
            END
        """),
    ORGANIZATION(
        "id uuid",
        """
        NULLIF(current_setting('app.xact_id', true), '') = pg_current_xact_id_if_assigned()::text
        AND NULLIF(current_setting('app.env', true), '') IN ('production', 'sandbox')
        AND id = NULLIF(current_setting('app.org_id', true), '')::uuid
        AND NULLIF(current_setting('app.scope', true), '') = 'org'
        """);

    final String columns;
    final String expression;

    PolicyVariant(String columns, String expression) {
      this.columns = columns;
      this.expression = expression;
    }

    static PolicyVariant of(String table) {
      return switch (table) {
        case "public.organization" -> ORGANIZATION;
        case "public.account" -> ACCOUNT;
        default -> STANDARD;
      };
    }
  }

  @Container private static final PostgreSQLContainer POSTGRES = MigratedPostgres.newContainer();

  private static MigratedPostgres database;

  /** Expressão de cada variante como o PostgreSQL a guarda, lida de uma política de referência. */
  private static Map<PolicyVariant, String> referenceExpressions;

  /** As migrações sobre as quais os testes rodam; a cadeia de outro administrador troca aqui. */
  MigratedPostgres migrated(PostgreSQLContainer container) throws SQLException {
    return MigratedPostgres.migrate(container);
  }

  @BeforeAll
  void migrate() throws SQLException {
    database = migrated(POSTGRES);
    referenceExpressions = referenceExpressions();
  }

  /**
   * Cria, numa transação desfeita, uma tabela de referência por variante com a política escrita a
   * partir do texto fixo, e lê a expressão normalizada pelo {@code pg_get_expr}.
   */
  private static Map<PolicyVariant, String> referenceExpressions() throws SQLException {
    Map<PolicyVariant, String> expressions = new java.util.EnumMap<>(PolicyVariant.class);
    try (Connection admin = database.admin()) {
      admin.setAutoCommit(false);
      try (Statement statement = admin.createStatement()) {
        statement.execute("CREATE SCHEMA policy_reference");
        for (PolicyVariant variant : PolicyVariant.values()) {
          String table = "policy_reference." + variant.name().toLowerCase(java.util.Locale.ROOT);
          statement.execute("CREATE TABLE " + table + " (" + variant.columns + ")");
          statement.execute(
              "CREATE POLICY tenant_isolation ON "
                  + table
                  + " USING ("
                  + variant.expression
                  + ") WITH CHECK ("
                  + variant.expression
                  + ")");
          List<String> using =
              strings(
                  admin,
                  "SELECT pg_get_expr(polqual, polrelid) || '|' || pg_get_expr(polwithcheck,"
                      + " polrelid) FROM pg_catalog.pg_policy WHERE polrelid = '"
                      + table
                      + "'::regclass");
          String[] parts = using.getFirst().split("\\|");
          assertThat(parts[0]).isEqualTo(parts[1]);
          expressions.put(variant, parts[0]);
        }
      } finally {
        admin.rollback();
      }
    }
    return expressions;
  }

  // Catálogo de tabelas

  /** Tabelas de tenant (ver {@link #TENANT_TABLES_SQL}) sem RLS ligado e forçado. */
  static List<String> tenantTablesWithoutForcedRls(Connection connection) throws SQLException {
    return strings(
        connection,
        TENANT_TABLES_SQL
            + """
             SELECT t.name
               FROM tenant t
              WHERE NOT (t.relrowsecurity AND t.relforcerowsecurity)
              ORDER BY 1
            """);
  }

  /** Tabelas de tenant encontradas no catálogo. */
  static List<String> tenantTables(Connection connection) throws SQLException {
    return strings(connection, TENANT_TABLES_SQL + " SELECT t.name FROM tenant t ORDER BY 1");
  }

  /** Tabelas de tenant com a coluna account_id. */
  static List<String> tenantTablesWithAccountId(Connection connection) throws SQLException {
    return strings(
        connection,
        TENANT_TABLES_SQL
            + """
             SELECT t.name
               FROM tenant t
               JOIN pg_catalog.pg_attribute a
                 ON a.attrelid = t.oid AND a.attname = 'account_id'
                AND a.attnum > 0 AND NOT a.attisdropped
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
      statement.setArray(1, connection.createArrayOf("text", APPLICATION_LOGIN_ROLES.toArray()));
      return strings(statement);
    }
  }

  /**
   * Objetos da aplicação com dono inesperado: relações que não são do app_migrator (salvo o
   * histórico do Flyway) e funções que não são do app_migrator, do app_bootstrap nem do app_queue.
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
           AND r.rolname NOT IN ('app_migrator', 'app_bootstrap', 'app_queue')
         ORDER BY 1
        """);
  }

  /**
   * Papéis de runtime e o app_migrator que são membros, direto ou por herança, de um papel
   * privilegiado: com SUPERUSER, BYPASSRLS, CREATEROLE, CREATEDB ou REPLICATION, o app_bootstrap, o
   * app_queue, o app_migrator, o dono do banco corrente ({@code datdba}) ou dono de schema, relação
   * ou função fora dos schemas do sistema. O membro chegaria ao privilégio por SET ROLE.
   */
  static List<String> rolesThatReachPrivilegedRoles(Connection connection) throws SQLException {
    List<String> members = new ArrayList<>(APPLICATION_LOGIN_ROLES);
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
                  OR r.rolname IN ('app_bootstrap', 'app_queue', 'app_migrator')
                  OR r.oid IN (SELECT owner FROM application_owners)
                  OR r.oid = (SELECT d.datdba FROM pg_catalog.pg_database d
                               WHERE d.datname = pg_catalog.current_database())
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

  /** Papéis de runtime com TRUNCATE em tabela de tenant: a RLS não filtra TRUNCATE. */
  static List<String> runtimeRolesThatTruncateTenantTables(Connection connection)
      throws SQLException {
    try (PreparedStatement statement =
        connection.prepareStatement(
            TENANT_TABLES_SQL
                + """
                 SELECT role_name || ' ' || t.name
                   FROM tenant t, unnest(?::text[]) AS role_name
                  WHERE pg_catalog.has_table_privilege(role_name, t.oid, 'TRUNCATE')
                  ORDER BY 1
                """)) {
      statement.setArray(1, connection.createArrayOf("text", APPLICATION_LOGIN_ROLES.toArray()));
      return strings(statement);
    }
  }

  @Test
  void everyTenantTableHasForcedRowLevelSecurity() throws SQLException {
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
        statement.execute("CREATE TABLE bait_organization_only (id uuid, organization_id uuid)");
        statement.execute("ALTER TABLE public.organization NO FORCE ROW LEVEL SECURITY");

        assertThat(tenantTablesWithoutForcedRls(admin))
            .containsExactly(
                "public.bait_enabled_only",
                "public.bait_organization_only",
                "public.bait_without_rls",
                "public.organization");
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
        statement.execute("GRANT TRUNCATE ON public.organization TO app_api");

        assertThat(runtimeRolesThatTruncateTenantTables(admin))
            .containsExactlyInAnyOrder(
                "app_api public.organization", "app_worker public.bait_truncatable");
      } finally {
        admin.rollback();
      }
    }
  }

  @Test
  void migrationsAfterTheBaselineCreateObjectsOwnedByTheMigrator() throws SQLException {
    String url = database.createDatabase("okei_owner_pattern");

    database.migrateDatabase(url, "classpath:db/owner-pattern");

    try (Connection probe =
        DriverManager.getConnection(url, POSTGRES.getUsername(), POSTGRES.getPassword())) {
      assertThat(
              strings(
                  probe,
                  "SELECT version || ' ' || success FROM flyway_schema_history ORDER BY"
                      + " installed_rank"))
          .containsExactly(
              "1 true",
              "2 true",
              "3 true",
              "4 true",
              "5 true",
              "6 true",
              "7 true",
              "10 true",
              "11 true",
              "12 true",
              "13 true",
              "14 true",
              "15 true",
              "16 true",
              "19 true",
              "21 true",
              "22 true",
              "23 true",
              "24 true",
              "27 true",
              "28 true",
              "29 true",
              "1000 true");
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

  // Política, grants e chaves das tabelas de tenant

  /**
   * Desvios da política de cada tabela de tenant: mais de uma política ou nenhuma, nome diferente
   * de tenant_isolation, política restritiva, comando ou papel restrito, e USING ou WITH CHECK
   * diferente da expressão da variante.
   */
  static List<String> tenantPolicyViolations(Connection connection) throws SQLException {
    List<String> violations = new ArrayList<>();
    Map<String, Integer> policies = new TreeMap<>();
    try (PreparedStatement statement =
            connection.prepareStatement(
                TENANT_TABLES_SQL
                    + """
                     SELECT t.name, p.polname, p.polpermissive, p.polcmd::text,
                            p.polroles = ARRAY[0::oid],
                            pg_catalog.pg_get_expr(p.polqual, p.polrelid),
                            pg_catalog.pg_get_expr(p.polwithcheck, p.polrelid)
                       FROM tenant t
                       LEFT JOIN pg_catalog.pg_policy p ON p.polrelid = t.oid
                      ORDER BY 1, 2
                    """);
        ResultSet result = statement.executeQuery()) {
      while (result.next()) {
        String table = result.getString(1);
        String name = result.getString(2);
        policies.merge(table, name == null ? 0 : 1, Integer::sum);
        if (name == null) {
          continue;
        }
        String expected = referenceExpressions.get(PolicyVariant.of(table));
        if (!name.equals("tenant_isolation")) {
          violations.add(table + " name " + name);
        }
        if (!result.getBoolean(3)) {
          violations.add(table + " restrictive " + name);
        }
        if (!result.getString(4).equals("*")) {
          violations.add(table + " command " + name);
        }
        if (!result.getBoolean(5)) {
          violations.add(table + " roles " + name);
        }
        if (!expected.equals(result.getString(6))) {
          violations.add(table + " using " + name);
        }
        if (!expected.equals(result.getString(7))) {
          violations.add(table + " with check " + name);
        }
      }
    }
    policies.forEach((table, count) -> {
      if (count != 1) {
        violations.add(table + " policies " + count);
      }
    });
    violations.sort(null);
    return violations;
  }

  /**
   * Papéis de runtime com UPDATE numa coluna de tenant: organization_id, account_id e environment
   * em toda tabela de tenant, e o id de organization e de account. Conta o grant de tabela e o de
   * coluna.
   */
  static List<String> runtimeRolesThatUpdateTenantColumns(Connection connection)
      throws SQLException {
    try (PreparedStatement statement =
        connection.prepareStatement(
            TENANT_TABLES_SQL
                + """
                 SELECT role_name || ' ' || t.name || ' ' || a.attname
                   FROM tenant t
                   JOIN pg_catalog.pg_attribute a
                     ON a.attrelid = t.oid AND a.attnum > 0 AND NOT a.attisdropped
                    AND (a.attname IN ('organization_id', 'account_id', 'environment')
                         OR (a.attname = 'id'
                             AND t.name IN ('public.organization', 'public.account'))),
                        unnest(?::text[]) AS role_name
                  WHERE pg_catalog.has_column_privilege(role_name, t.oid, a.attnum, 'UPDATE')
                  ORDER BY 1
                """)) {
      statement.setArray(1, connection.createArrayOf("text", APPLICATION_LOGIN_ROLES.toArray()));
      return strings(statement);
    }
  }

  /** Privilégios dos papéis de runtime em organization e account, por tabela ou por coluna. */
  static List<String> runtimeGrantsOnOrganizationAndAccount(Connection connection)
      throws SQLException {
    return runtimeGrantsOn(connection, "public.organization", "public.account");
  }

  /** Privilégios dos papéis de runtime nas tabelas, por tabela ou por coluna. */
  static List<String> runtimeGrantsOn(Connection connection, String... tables) throws SQLException {
    try (PreparedStatement statement =
        connection.prepareStatement(
            """
            SELECT role_name || ' ' || table_name || ' ' || privilege
              FROM unnest(?::text[]) AS role_name,
                   unnest(?::text[]) AS table_name,
                   unnest(?::text[]) AS privilege
             WHERE CASE WHEN privilege IN ('SELECT', 'INSERT', 'UPDATE', 'REFERENCES')
                        THEN pg_catalog.has_any_column_privilege(role_name, table_name, privilege)
                        ELSE pg_catalog.has_table_privilege(role_name, table_name, privilege)
                   END
             ORDER BY 1
            """)) {
      statement.setArray(1, connection.createArrayOf("text", RUNTIME_ROLES.toArray()));
      statement.setArray(2, connection.createArrayOf("text", tables));
      statement.setArray(3, connection.createArrayOf("text", TABLE_PRIVILEGES.toArray()));
      return strings(statement);
    }
  }

  /**
   * Tabelas de tenant sem as chaves do trio coerente: com account_id e sem a chave composta
   * (account_id, organization_id, environment) para account (id, organization_id, environment); com
   * account_id anulável, ou a própria account, sem organization_id para organization (id). Chave
   * criada com NOT VALID não conta.
   */
  static List<String> tenantTablesWithoutTenantKeys(Connection connection) throws SQLException {
    return strings(
        connection,
        TENANT_TABLES_SQL
            + """
            , foreign_key AS (
              SELECT k.conrelid, k.confrelid,
                     ARRAY(SELECT a.attname::text
                             FROM unnest(k.conkey) WITH ORDINALITY AS u(attnum, position)
                             JOIN pg_catalog.pg_attribute a
                               ON a.attrelid = k.conrelid AND a.attnum = u.attnum
                            ORDER BY u.position) AS columns,
                     ARRAY(SELECT a.attname::text
                             FROM unnest(k.confkey) WITH ORDINALITY AS u(attnum, position)
                             JOIN pg_catalog.pg_attribute a
                               ON a.attrelid = k.confrelid AND a.attnum = u.attnum
                            ORDER BY u.position) AS referenced
                FROM pg_catalog.pg_constraint k
               WHERE k.contype = 'f' AND k.convalidated
            ),
            account_column AS (
              SELECT t.name, t.oid, a.attnotnull
                FROM tenant t
                JOIN pg_catalog.pg_attribute a
                  ON a.attrelid = t.oid AND a.attname = 'account_id'
                 AND a.attnum > 0 AND NOT a.attisdropped
            )
            SELECT c.name || ' account key'
              FROM account_column c
             WHERE NOT EXISTS (
                     SELECT 1 FROM foreign_key k
                      WHERE k.conrelid = c.oid
                        AND k.confrelid = to_regclass('public.account')
                        AND k.columns = ARRAY['account_id', 'organization_id', 'environment']
                        AND k.referenced = ARRAY['id', 'organization_id', 'environment'])
            UNION ALL
            SELECT t.name || ' organization key'
              FROM tenant t
              LEFT JOIN account_column c ON c.oid = t.oid
             WHERE (t.name = 'public.account' OR NOT c.attnotnull)
               AND NOT EXISTS (
                     SELECT 1 FROM foreign_key k
                      WHERE k.conrelid = t.oid
                        AND k.confrelid = to_regclass('public.organization')
                        AND k.columns = ARRAY['organization_id']
                        AND k.referenced = ARRAY['id'])
             ORDER BY 1
            """);
  }

  @Test
  void tenantTablesAreTheFixedList() throws SQLException {
    try (Connection admin = database.admin()) {
      assertThat(tenantTables(admin)).containsExactlyInAnyOrderElementsOf(TENANT_TABLES.keySet());
      assertThat(tenantTablesWithAccountId(admin))
          .containsExactlyElementsOf(TENANT_TABLES_WITH_ACCOUNT_ID);
    }
  }

  /**
   * account_id nulo só nas tabelas com linha de organização. Uma tabela nova que aceite conta nula
   * sem entrar na lista, ou uma da lista que passe a exigir conta, reprova.
   */
  @Test
  void onlyTheListedTenantTablesAcceptANullAccount() throws SQLException {
    try (Connection admin = database.admin()) {
      assertThat(
              strings(
                  admin,
                  TENANT_TABLES_SQL
                      + """
                       SELECT t.name
                         FROM tenant t
                         JOIN pg_catalog.pg_attribute a
                           ON a.attrelid = t.oid AND a.attname = 'account_id'
                          AND a.attnum > 0 AND NOT a.attisdropped
                        WHERE NOT a.attnotnull
                        ORDER BY 1
                      """))
          .containsExactlyElementsOf(TENANT_TABLES_WITH_ORGANIZATION_ROWS);
    }
  }

  @Test
  void everyTenantTableHasOnlyTheTenantIsolationPolicyOfItsVariant() throws SQLException {
    try (Connection admin = database.admin()) {
      assertThat(tenantPolicyViolations(admin)).isEmpty();
    }
  }

  /** Política no padrão, escrita a partir de uma expressão. */
  private static String policy(String table, String using, @Nullable String withCheck) {
    return "CREATE POLICY tenant_isolation ON "
        + table
        + " USING ("
        + using
        + ")"
        + (withCheck == null ? "" : " WITH CHECK (" + withCheck + ")");
  }

  private static final String STANDARD = PolicyVariant.STANDARD.expression;
  private static final String BAIT_TABLE =
      "CREATE TABLE bait_tenant (id uuid, organization_id uuid, account_id uuid, environment"
          + " text)";
  private static final String BAIT_RLS =
      "ALTER TABLE bait_tenant ENABLE ROW LEVEL SECURITY; ALTER TABLE bait_tenant FORCE ROW LEVEL"
          + " SECURITY";

  static Stream<Arguments> policyBaits() {
    String withoutTransactionMark =
        STANDARD.replace(
            "NULLIF(current_setting('app.xact_id', true), '') ="
                + " pg_current_xact_id_if_assigned()::text\nAND ",
            "");
    String elseTrue = STANDARD.replace("ELSE false", "ELSE true");
    return Stream.of(
        Arguments.of(
            "sem a condição de app.xact_id",
            List.of(
                BAIT_TABLE,
                BAIT_RLS,
                policy("bait_tenant", withoutTransactionMark, withoutTransactionMark)),
            List.of(
                "public.bait_tenant using tenant_isolation",
                "public.bait_tenant with check tenant_isolation")),
        Arguments.of(
            "segunda política permissiva",
            List.of(
                BAIT_TABLE,
                BAIT_RLS,
                policy("bait_tenant", STANDARD, STANDARD),
                "CREATE POLICY bait_extra ON bait_tenant USING (true)"),
            List.of(
                "public.bait_tenant name bait_extra",
                "public.bait_tenant policies 2",
                "public.bait_tenant using bait_extra",
                "public.bait_tenant with check bait_extra")),
        Arguments.of(
            "política RESTRICTIVE",
            List.of(
                BAIT_TABLE,
                BAIT_RLS,
                "CREATE POLICY tenant_isolation ON bait_tenant AS RESTRICTIVE USING ("
                    + STANDARD
                    + ") WITH CHECK ("
                    + STANDARD
                    + ")"),
            List.of("public.bait_tenant restrictive tenant_isolation")),
        Arguments.of(
            "sem WITH CHECK",
            List.of(BAIT_TABLE, BAIT_RLS, policy("bait_tenant", STANDARD, null)),
            List.of("public.bait_tenant with check tenant_isolation")),
        Arguments.of(
            "ELSE true no CASE do escopo",
            List.of(BAIT_TABLE, BAIT_RLS, policy("bait_tenant", elseTrue, elseTrue)),
            List.of(
                "public.bait_tenant using tenant_isolation",
                "public.bait_tenant with check tenant_isolation")),
        Arguments.of(
            "política só de SELECT",
            List.of(
                BAIT_TABLE,
                BAIT_RLS,
                "CREATE POLICY tenant_isolation ON bait_tenant FOR SELECT USING ("
                    + STANDARD
                    + ")"),
            List.of(
                "public.bait_tenant command tenant_isolation",
                "public.bait_tenant with check tenant_isolation")),
        Arguments.of(
            "política só para um papel",
            List.of(
                BAIT_TABLE,
                BAIT_RLS,
                "CREATE POLICY tenant_isolation ON bait_tenant TO app_api USING ("
                    + STANDARD
                    + ") WITH CHECK ("
                    + STANDARD
                    + ")"),
            List.of("public.bait_tenant roles tenant_isolation")),
        Arguments.of(
            "tabela com organization_id, sem account_id e sem RLS",
            List.of("CREATE TABLE bait_tenant (id uuid, organization_id uuid)"),
            List.of("public.bait_tenant policies 0")),
        Arguments.of(
            "variante de account copiada numa tabela comum",
            List.of(
                BAIT_TABLE,
                BAIT_RLS,
                policy(
                    "bait_tenant",
                    PolicyVariant.ACCOUNT.expression,
                    PolicyVariant.ACCOUNT.expression)),
            List.of(
                "public.bait_tenant using tenant_isolation",
                "public.bait_tenant with check tenant_isolation")));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("policyBaits")
  void policyCheckPointsToEachBait(String description, List<String> ddl, List<String> expected)
      throws SQLException {
    try (Connection admin = database.admin()) {
      admin.setAutoCommit(false);
      try (Statement statement = admin.createStatement()) {
        for (String command : ddl) {
          statement.execute(command);
        }
        assertThat(tenantPolicyViolations(admin)).containsExactlyElementsOf(expected);
      } finally {
        admin.rollback();
      }
    }
  }

  /**
   * Isca na tabela real de credenciais: a política sem o {@code WITH CHECK} e a tabela sem a chave
   * composta e sem a chave para {@code organization}, numa transação desfeita.
   */
  @Test
  void catalogChecksPointToTheCredentialTableWithoutItsControls() throws SQLException {
    try (Connection admin = database.admin()) {
      admin.setAutoCommit(false);
      try (Statement statement = admin.createStatement()) {
        statement.execute("DROP POLICY tenant_isolation ON public.api_credential");
        statement.execute(policy("public.api_credential", STANDARD, null));
        statement.execute(
            "ALTER TABLE public.api_credential DROP CONSTRAINT api_credential_account_fkey");
        statement.execute(
            "ALTER TABLE public.api_credential"
                + " DROP CONSTRAINT api_credential_organization_id_fkey");

        assertThat(tenantPolicyViolations(admin))
            .containsExactly("public.api_credential with check tenant_isolation");
        assertThat(tenantTablesWithoutTenantKeys(admin))
            .containsExactly(
                "public.api_credential account key", "public.api_credential organization key");
      } finally {
        admin.rollback();
      }
    }
  }

  /** Isca no registro de idempotência: sem RLS forçada, sem WITH CHECK e sem as duas chaves. */
  @Test
  void catalogChecksPointToTheIdempotencyTableWithoutItsControls() throws SQLException {
    try (Connection admin = database.admin()) {
      admin.setAutoCommit(false);
      try (Statement statement = admin.createStatement()) {
        statement.execute("ALTER TABLE public.idempotency_record NO FORCE ROW LEVEL SECURITY");
        statement.execute("DROP POLICY tenant_isolation ON public.idempotency_record");
        statement.execute(policy("public.idempotency_record", STANDARD, null));
        statement.execute(
            "ALTER TABLE public.idempotency_record DROP CONSTRAINT idempotency_record_account_fkey");
        statement.execute(
            "ALTER TABLE public.idempotency_record"
                + " DROP CONSTRAINT idempotency_record_organization_id_fkey");

        assertThat(tenantTablesWithoutForcedRls(admin))
            .containsExactly("public.idempotency_record");
        assertThat(tenantPolicyViolations(admin))
            .containsExactly("public.idempotency_record with check tenant_isolation");
        assertThat(tenantTablesWithoutTenantKeys(admin))
            .containsExactly(
                "public.idempotency_record account key",
                "public.idempotency_record organization key");
      } finally {
        admin.rollback();
      }
    }
  }

  /**
   * Isca nas tabelas do envelope: a política de {@code envelope} sem a comparação de {@code
   * environment} e {@code signer} sem a chave composta para {@code account}, numa transação
   * desfeita.
   */
  @Test
  void catalogChecksPointToEnvelopeTablesWithoutTheirControls() throws SQLException {
    try (Connection admin = database.admin()) {
      admin.setAutoCommit(false);
      try (Statement statement = admin.createStatement()) {
        String withoutEnvironment =
            STANDARD.replace(
                "AND environment = NULLIF(current_setting('app.env', true), '')\n", "");
        assertThat(withoutEnvironment).isNotEqualTo(STANDARD);
        statement.execute("DROP POLICY tenant_isolation ON public.envelope");
        statement.execute(policy("public.envelope", withoutEnvironment, withoutEnvironment));
        statement.execute("ALTER TABLE public.signer DROP CONSTRAINT signer_account_fkey");

        assertThat(tenantPolicyViolations(admin))
            .containsExactly(
                "public.envelope using tenant_isolation",
                "public.envelope with check tenant_isolation");
        assertThat(tenantTablesWithoutTenantKeys(admin))
            .containsExactly("public.signer account key");
      } finally {
        admin.rollback();
      }
    }
  }

  @Test
  void policyCheckPointsToARealTablePolicyWithoutTheTransactionMark() throws SQLException {
    try (Connection admin = database.admin()) {
      admin.setAutoCommit(false);
      try (Statement statement = admin.createStatement()) {
        String withoutMark =
            PolicyVariant.ACCOUNT.expression.replace(
                "NULLIF(current_setting('app.xact_id', true), '') ="
                    + " pg_current_xact_id_if_assigned()::text\nAND ",
                "");
        statement.execute("DROP POLICY tenant_isolation ON public.account");
        statement.execute(policy("public.account", withoutMark, withoutMark));

        assertThat(tenantPolicyViolations(admin))
            .containsExactly(
                "public.account using tenant_isolation",
                "public.account with check tenant_isolation");
      } finally {
        admin.rollback();
      }
    }
  }

  @Test
  void runtimeRolesDoNotUpdateTenantColumns() throws SQLException {
    try (Connection admin = database.admin()) {
      assertThat(runtimeRolesThatUpdateTenantColumns(admin)).isEmpty();
    }
  }

  @Test
  void tenantColumnCheckPointsToUpdateGrants() throws SQLException {
    try (Connection admin = database.admin()) {
      admin.setAutoCommit(false);
      try (Statement statement = admin.createStatement()) {
        statement.execute("GRANT UPDATE (environment) ON public.job TO app_worker");
        statement.execute("GRANT UPDATE (id) ON public.account TO app_seal");
        statement.execute("GRANT UPDATE ON public.organization TO app_api");
        statement.execute("CREATE TABLE bait_org_only (id uuid, organization_id uuid)");
        statement.execute("GRANT UPDATE (organization_id) ON bait_org_only TO app_validator");

        assertThat(runtimeRolesThatUpdateTenantColumns(admin))
            .containsExactly(
                "app_api public.organization id",
                "app_seal public.account id",
                "app_validator public.bait_org_only organization_id",
                "app_worker public.job environment");
      } finally {
        admin.rollback();
      }
    }
  }

  @Test
  void runtimeRolesOnlyReadOrganizationAndAccount() throws SQLException {
    try (Connection admin = database.admin()) {
      assertThat(runtimeGrantsOnOrganizationAndAccount(admin))
          .containsExactlyInAnyOrderElementsOf(ORGANIZATION_AND_ACCOUNT_GRANTS);
    }
  }

  @Test
  void grantMatrixCheckPointsToWritesAndToTheValidator() throws SQLException {
    try (Connection admin = database.admin()) {
      admin.setAutoCommit(false);
      try (Statement statement = admin.createStatement()) {
        statement.execute("GRANT INSERT (name) ON public.account TO app_api");
        statement.execute("GRANT UPDATE (status) ON public.organization TO app_worker");
        statement.execute("GRANT DELETE ON public.account TO app_seal");
        statement.execute("GRANT SELECT ON public.organization TO app_validator");

        List<String> expected = new ArrayList<>(ORGANIZATION_AND_ACCOUNT_GRANTS);
        expected.addAll(
            List.of(
                "app_api public.account INSERT",
                "app_seal public.account DELETE",
                "app_validator public.organization SELECT",
                "app_worker public.organization UPDATE"));
        expected.sort(null);
        assertThat(runtimeGrantsOnOrganizationAndAccount(admin))
            .containsExactlyInAnyOrderElementsOf(expected);
      } finally {
        admin.rollback();
      }
    }
  }

  @Test
  void runtimeRolesHaveExactlyTheIdempotencyRecordGrants() throws SQLException {
    try (Connection admin = database.admin()) {
      assertThat(runtimeGrantsOn(admin, "public.idempotency_record"))
          .containsExactlyInAnyOrderElementsOf(IDEMPOTENCY_RECORD_GRANTS);
    }
  }

  @Test
  void runtimeRolesHaveExactlyTheOutboxEventGrants() throws SQLException {
    try (Connection admin = database.admin()) {
      assertThat(runtimeGrantsOn(admin, "public.outbox_event"))
          .containsExactlyInAnyOrderElementsOf(OUTBOX_EVENT_GRANTS);
    }
  }

  /** Um UPDATE por coluna, um DELETE ou o acesso do validador aparecem na matriz. */
  @Test
  void outboxEventGrantCheckPointsToAnUpdateADeleteAndTheValidator() throws SQLException {
    try (Connection admin = database.admin()) {
      admin.setAutoCommit(false);
      try (Statement statement = admin.createStatement()) {
        statement.execute("GRANT UPDATE (dispatched_at) ON public.outbox_event TO app_worker");
        statement.execute("GRANT DELETE ON public.outbox_event TO app_api");
        statement.execute("GRANT SELECT ON public.outbox_event TO app_validator");

        List<String> expected = new ArrayList<>(OUTBOX_EVENT_GRANTS);
        expected.addAll(
            List.of(
                "app_worker public.outbox_event UPDATE",
                "app_api public.outbox_event DELETE",
                "app_validator public.outbox_event SELECT"));
        assertThat(runtimeGrantsOn(admin, "public.outbox_event"))
            .containsExactlyInAnyOrderElementsOf(expected);
      } finally {
        admin.rollback();
      }
    }
  }

  @Test
  void runtimeRolesHaveExactlyTheNotificationGrants() throws SQLException {
    try (Connection admin = database.admin()) {
      assertThat(runtimeGrantsOn(admin, "public.notification"))
          .containsExactlyInAnyOrderElementsOf(NOTIFICATION_GRANTS);
    }
  }

  /** O worker que muda o estado ou lê, a API que grava e o validador aparecem na matriz. */
  @Test
  void notificationGrantCheckPointsToAnUpdateAReadAndTheValidator() throws SQLException {
    try (Connection admin = database.admin()) {
      admin.setAutoCommit(false);
      try (Statement statement = admin.createStatement()) {
        statement.execute("GRANT UPDATE (status), SELECT ON public.notification TO app_worker");
        statement.execute("GRANT INSERT ON public.notification TO app_api");
        statement.execute("GRANT SELECT ON public.notification TO app_validator");

        List<String> expected = new ArrayList<>(NOTIFICATION_GRANTS);
        expected.addAll(
            List.of(
                "app_worker public.notification UPDATE",
                "app_worker public.notification SELECT",
                "app_api public.notification INSERT",
                "app_validator public.notification SELECT"));
        assertThat(runtimeGrantsOn(admin, "public.notification"))
            .containsExactlyInAnyOrderElementsOf(expected);
      } finally {
        admin.rollback();
      }
    }
  }

  @Test
  void runtimeRolesHaveExactlyTheAnchorGrants() throws SQLException {
    try (Connection admin = database.admin()) {
      assertThat(runtimeGrantsOn(admin, ANCHOR_TABLES))
          .containsExactlyInAnyOrderElementsOf(ANCHOR_GRANTS);
    }
  }

  /**
   * O INSERT do reconhecimento pelo worker, um UPDATE por coluna e um DELETE em checkpoint aparecem
   * na matriz.
   */
  @Test
  void anchorGrantCheckPointsToTheAcknowledgementAndToWrites() throws SQLException {
    try (Connection admin = database.admin()) {
      admin.setAutoCommit(false);
      try (Statement statement = admin.createStatement()) {
        statement.execute("GRANT INSERT ON public.audit_anchor_halt_ack TO app_worker");
        statement.execute("GRANT UPDATE (tsa_token) ON public.audit_checkpoint TO app_worker");
        statement.execute("GRANT DELETE ON public.audit_checkpoint_leaf TO app_api");

        List<String> expected = new ArrayList<>(ANCHOR_GRANTS);
        expected.addAll(
            List.of(
                "app_worker public.audit_anchor_halt_ack INSERT",
                "app_worker public.audit_checkpoint UPDATE",
                "app_api public.audit_checkpoint_leaf DELETE"));
        assertThat(runtimeGrantsOn(admin, ANCHOR_TABLES))
            .containsExactlyInAnyOrderElementsOf(expected);
      } finally {
        admin.rollback();
      }
    }
  }

  /** Um UPDATE por coluna, um TRUNCATE ou o acesso do selo aparecem na matriz. */
  @Test
  void idempotencyRecordGrantCheckPointsToAnUpdateOfTheResource() throws SQLException {
    try (Connection admin = database.admin()) {
      admin.setAutoCommit(false);
      try (Statement statement = admin.createStatement()) {
        statement.execute("GRANT UPDATE (resource_id) ON public.idempotency_record TO app_api");
        statement.execute("GRANT TRUNCATE ON public.idempotency_record TO app_worker");
        statement.execute("GRANT SELECT ON public.idempotency_record TO app_seal");

        List<String> expected = new ArrayList<>(IDEMPOTENCY_RECORD_GRANTS);
        expected.addAll(
            List.of(
                "app_api public.idempotency_record UPDATE",
                "app_seal public.idempotency_record SELECT",
                "app_worker public.idempotency_record TRUNCATE"));
        assertThat(runtimeGrantsOn(admin, "public.idempotency_record"))
            .containsExactlyInAnyOrderElementsOf(expected);
      } finally {
        admin.rollback();
      }
    }
  }

  @Test
  void runtimeRolesHaveExactlyTheRateLimitBucketGrants() throws SQLException {
    try (Connection admin = database.admin()) {
      assertThat(runtimeGrantsOn(admin, "public.rate_limit_bucket"))
          .containsExactlyInAnyOrderElementsOf(RATE_LIMIT_BUCKET_GRANTS);
    }
  }

  /** Um acesso do worker, do selo ou do validador, ou um TRUNCATE da API, aparece na matriz. */
  @Test
  void rateLimitBucketGrantCheckPointsToTheOtherRoles() throws SQLException {
    try (Connection admin = database.admin()) {
      admin.setAutoCommit(false);
      try (Statement statement = admin.createStatement()) {
        statement.execute("GRANT SELECT ON public.rate_limit_bucket TO app_worker");
        statement.execute("GRANT UPDATE (state) ON public.rate_limit_bucket TO app_seal");
        statement.execute("GRANT DELETE ON public.rate_limit_bucket TO app_validator");
        statement.execute("GRANT TRUNCATE ON public.rate_limit_bucket TO app_api");

        List<String> expected = new ArrayList<>(RATE_LIMIT_BUCKET_GRANTS);
        expected.addAll(
            List.of(
                "app_api public.rate_limit_bucket TRUNCATE",
                "app_seal public.rate_limit_bucket UPDATE",
                "app_validator public.rate_limit_bucket DELETE",
                "app_worker public.rate_limit_bucket SELECT"));
        assertThat(runtimeGrantsOn(admin, "public.rate_limit_bucket"))
            .containsExactlyInAnyOrderElementsOf(expected);
      } finally {
        admin.rollback();
      }
    }
  }

  @Test
  void runtimeRolesHaveExactlyTheControlRunGrants() throws SQLException {
    try (Connection admin = database.admin()) {
      assertThat(runtimeGrantsOn(admin, "public.control_run"))
          .containsExactlyInAnyOrderElementsOf(CONTROL_RUN_GRANTS);
    }
  }

  /** Um acesso de outro papel, ou um DELETE do worker, aparece na matriz. */
  @Test
  void controlRunGrantCheckPointsToTheOtherRolesAndToADelete() throws SQLException {
    try (Connection admin = database.admin()) {
      admin.setAutoCommit(false);
      try (Statement statement = admin.createStatement()) {
        statement.execute("GRANT SELECT ON public.control_run TO app_api");
        statement.execute("GRANT DELETE ON public.control_run TO app_worker");

        List<String> expected = new ArrayList<>(CONTROL_RUN_GRANTS);
        expected.addAll(
            List.of("app_api public.control_run SELECT", "app_worker public.control_run DELETE"));
        assertThat(runtimeGrantsOn(admin, "public.control_run"))
            .containsExactlyInAnyOrderElementsOf(expected);
      } finally {
        admin.rollback();
      }
    }
  }

  @Test
  void everyTenantTableHasTheTenantKeys() throws SQLException {
    try (Connection admin = database.admin()) {
      assertThat(tenantTablesWithoutTenantKeys(admin)).isEmpty();
    }
  }

  @Test
  void tenantKeyCheckPointsToTablesWithoutTheKeys() throws SQLException {
    try (Connection admin = database.admin()) {
      admin.setAutoCommit(false);
      try (Statement statement = admin.createStatement()) {
        statement.execute(
            "CREATE TABLE bait_without_key (organization_id uuid NOT NULL, account_id uuid NOT"
                + " NULL, environment text NOT NULL)");
        statement.execute(
            "CREATE TABLE bait_nullable_account (organization_id uuid NOT NULL, account_id uuid,"
                + " environment text NOT NULL, FOREIGN KEY (account_id, organization_id,"
                + " environment) REFERENCES public.account (id, organization_id, environment))");
        statement.execute(
            "CREATE TABLE bait_not_valid (organization_id uuid NOT NULL, account_id uuid NOT"
                + " NULL, environment text NOT NULL)");
        statement.execute(
            "ALTER TABLE bait_not_valid ADD FOREIGN KEY (account_id, organization_id,"
                + " environment) REFERENCES public.account (id, organization_id, environment)"
                + " NOT VALID");
        statement.execute(
            "CREATE TABLE bait_wrong_order (organization_id uuid NOT NULL, account_id uuid NOT"
                + " NULL, environment text NOT NULL, FOREIGN KEY (organization_id, account_id,"
                + " environment) REFERENCES public.account (organization_id, id, environment))");
        statement.execute(
            "CREATE TABLE bait_with_keys (organization_id uuid NOT NULL REFERENCES"
                + " public.organization (id), account_id uuid, environment text NOT NULL,"
                + " FOREIGN KEY (account_id, organization_id, environment) REFERENCES"
                + " public.account (id, organization_id, environment))");
        statement.execute(
            "ALTER TABLE public.account DROP CONSTRAINT account_organization_id_fkey");

        assertThat(tenantTablesWithoutTenantKeys(admin))
            .containsExactlyInAnyOrder(
                "public.account organization key",
                "public.bait_nullable_account organization key",
                "public.bait_not_valid account key",
                "public.bait_without_key account key",
                "public.bait_wrong_order account key");
      } finally {
        admin.rollback();
      }
    }
  }

  // Matriz do app_ops e da tabela operator

  /**
   * Matriz completa do {@code app_ops} nas relações do banco, fixa no teste e nunca derivada da
   * migração. Privilégio de tabela como {@code tabela PRIVILÉGIO}; privilégio só de coluna como
   * {@code tabela.coluna PRIVILÉGIO}.
   */
  private static final List<String> OPS_GRANTS =
      List.of(
          "public.api_credential.created_at INSERT",
          "public.api_credential.environment INSERT",
          "public.api_credential.id INSERT",
          "public.api_credential.key_id INSERT",
          "public.api_credential.name INSERT",
          "public.api_credential.organization_id INSERT",
          "public.api_credential.scopes INSERT",
          "public.api_credential.secret_sha256 INSERT",
          "public.audit_chain INSERT",
          "public.audit_chain SELECT",
          "public.audit_chain.last_hash UPDATE",
          "public.audit_chain.last_seq UPDATE",
          "public.audit_event INSERT",
          "public.audit_event SELECT",
          "public.operator SELECT",
          "public.operator.created_at INSERT",
          "public.operator.created_by INSERT",
          "public.operator.display_name INSERT",
          "public.operator.id INSERT",
          "public.operator.status UPDATE",
          "public.operator.status_changed_at UPDATE",
          "public.operator.status_changed_by UPDATE",
          "public.organization.created_at INSERT",
          "public.organization.id INSERT",
          "public.organization.id SELECT",
          "public.organization.name INSERT",
          "public.organization.status SELECT",
          "public.organization.status UPDATE");

  /** Únicas funções que o {@code app_ops} executa fora dos schemas do sistema. */
  private static final List<String> OPS_FUNCTIONS =
      List.of("public.open_tenant_context(text, text, uuid, uuid)");

  /** Os papéis de runtime leem só id e status de operator; o validator não lê nada. */
  private static final Map<String, List<String>> RUNTIME_OPERATOR_GRANTS =
      Map.of(
          "app_api", List.of("public.operator.id SELECT", "public.operator.status SELECT"),
          "app_worker", List.of("public.operator.id SELECT", "public.operator.status SELECT"),
          "app_seal", List.of("public.operator.id SELECT", "public.operator.status SELECT"),
          "app_validator", List.of());

  /**
   * Privilégios do papel nas tabelas e visões fora dos schemas do sistema: o de tabela como {@code
   * tabela PRIVILÉGIO} e o que só existe em coluna como {@code tabela.coluna PRIVILÉGIO}. Com
   * {@code onlyTable}, só as linhas dessa tabela.
   */
  static List<String> privilegeMatrix(Connection connection, String role, String onlyTable)
      throws SQLException {
    try (PreparedStatement statement =
        connection.prepareStatement(
            """
            WITH relation AS (
              SELECT c.oid, n.nspname || '.' || c.relname AS name
                FROM pg_catalog.pg_class c
                JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
               WHERE c.relkind IN ('r', 'p', 'v', 'm', 'f')
                 AND n.nspname NOT IN ('pg_catalog', 'information_schema')
                 AND n.nspname NOT LIKE 'pg\\_toast%'
                 AND (?::text IS NULL OR n.nspname || '.' || c.relname = ?::text)
            )
            SELECT r.name || ' ' || p.privilege
              FROM relation r, unnest(?::text[]) AS p(privilege)
             WHERE pg_catalog.has_table_privilege(?, r.oid, p.privilege)
            UNION ALL
            SELECT r.name || '.' || a.attname || ' ' || p.privilege
              FROM relation r
              JOIN pg_catalog.pg_attribute a
                ON a.attrelid = r.oid AND a.attnum > 0 AND NOT a.attisdropped,
                   unnest(ARRAY['SELECT', 'INSERT', 'UPDATE', 'REFERENCES']) AS p(privilege)
             WHERE pg_catalog.has_column_privilege(?, r.oid, a.attnum, p.privilege)
               AND NOT pg_catalog.has_table_privilege(?, r.oid, p.privilege)
             ORDER BY 1
            """)) {
      statement.setString(1, onlyTable);
      statement.setString(2, onlyTable);
      statement.setArray(3, connection.createArrayOf("text", TABLE_PRIVILEGES.toArray()));
      statement.setString(4, role);
      statement.setString(5, role);
      statement.setString(6, role);
      return strings(statement);
    }
  }

  /** Funções fora dos schemas do sistema que o papel executa, com a assinatura. */
  static List<String> executableFunctions(Connection connection, String role) throws SQLException {
    try (PreparedStatement statement =
        connection.prepareStatement(
            """
            SELECT n.nspname || '.' || p.proname
                   || '(' || pg_catalog.oidvectortypes(p.proargtypes) || ')'
              FROM pg_catalog.pg_proc p
              JOIN pg_catalog.pg_namespace n ON n.oid = p.pronamespace
             WHERE n.nspname NOT IN ('pg_catalog', 'information_schema')
               AND pg_catalog.has_function_privilege(?, p.oid, 'EXECUTE')
             ORDER BY 1
            """)) {
      statement.setString(1, role);
      return strings(statement);
    }
  }

  @Test
  void opsRoleHasExactlyItsGrantMatrix() throws SQLException {
    try (Connection admin = database.admin()) {
      assertThat(privilegeMatrix(admin, OPS, null)).containsExactlyElementsOf(OPS_GRANTS);
      assertThat(executableFunctions(admin, OPS)).containsExactlyElementsOf(OPS_FUNCTIONS);
    }
  }

  @Test
  void runtimeRolesOnlyReadTheIdAndTheStatusOfOperators() throws SQLException {
    try (Connection admin = database.admin()) {
      for (Map.Entry<String, List<String>> role : RUNTIME_OPERATOR_GRANTS.entrySet()) {
        assertThat(privilegeMatrix(admin, role.getKey(), "public.operator"))
            .as(role.getKey())
            .containsExactlyElementsOf(role.getValue());
      }
    }
  }

  /**
   * Cada isca, numa transação desfeita, deixa a conferência vermelha: o privilégio de tabela em
   * operator no lugar do de coluna, o SELECT em api_credential e o EXECUTE de uma função de
   * bootstrap para o app_ops, o BYPASSRLS do app_ops e o INSERT em organization para o app_api.
   */
  @Test
  void opsMatrixChecksPointToEachBait() throws SQLException {
    try (Connection admin = database.admin()) {
      admin.setAutoCommit(false);
      try (Statement statement = admin.createStatement()) {
        statement.execute("GRANT UPDATE ON public.operator TO app_ops");
        statement.execute("GRANT SELECT (key_id) ON public.api_credential TO app_ops");
        statement.execute("GRANT EXECUTE ON FUNCTION public.resolve_credential(text) TO app_ops");
        statement.execute("GRANT INSERT (name) ON public.organization TO app_api");
        statement.execute("ALTER ROLE app_ops BYPASSRLS");

        assertThat(privilegeMatrix(admin, OPS, null))
            .contains("public.operator UPDATE", "public.api_credential.key_id SELECT")
            .doesNotContain("public.operator.status UPDATE");
        assertThat(executableFunctions(admin, OPS))
            .containsExactly(
                "public.open_tenant_context(text, text, uuid, uuid)",
                "public.resolve_credential(text)");
        assertThat(runtimeGrantsOnOrganizationAndAccount(admin))
            .contains("app_api public.organization INSERT");
        assertThat(
                strings(admin, "SELECT rolbypassrls::text FROM pg_roles WHERE rolname = 'app_ops'"))
            .containsExactly("true");
      } finally {
        admin.rollback();
      }
    }
    try (Connection admin = database.admin()) {
      assertThat(privilegeMatrix(admin, OPS, null)).containsExactlyElementsOf(OPS_GRANTS);
    }
  }

  // Restrições adiáveis

  /**
   * Restrições adiáveis do banco, com o modo inicial. Lista fixa no teste: a troca de escopo da
   * ferramenta antecipa só a conferência da cabeça da trilha, e uma restrição adiada nova rodaria
   * no {@code COMMIT} com o escopo aberto no fim. Quem cria outra revê a troca e acrescenta a
   * linha.
   */
  private static final List<String> DEFERRABLE_CONSTRAINTS =
      List.of("public.audit_event.audit_event_head_covers initially deferred");

  static List<String> deferrableConstraints(Connection connection) throws SQLException {
    return strings(
        connection,
        """
        SELECT n.nspname || '.' || c.relname || '.' || k.conname || ' '
               || CASE WHEN k.condeferred THEN 'initially deferred' ELSE 'initially immediate' END
          FROM pg_catalog.pg_constraint k
          JOIN pg_catalog.pg_class c ON c.oid = k.conrelid
          JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
         WHERE k.condeferrable
           AND n.nspname NOT IN ('pg_catalog', 'information_schema')
         ORDER BY 1
        """);
  }

  @Test
  void deferrableConstraintsAreTheFixedList() throws SQLException {
    try (Connection admin = database.admin()) {
      assertThat(deferrableConstraints(admin)).containsExactlyElementsOf(DEFERRABLE_CONSTRAINTS);
    }
  }

  /** Iscas, numa transação desfeita: chave adiada e gatilho de restrição adiável, novos. */
  @Test
  void deferrableConstraintCheckPointsToEachNewOne() throws SQLException {
    try (Connection admin = database.admin()) {
      admin.setAutoCommit(false);
      try (Statement statement = admin.createStatement()) {
        statement.execute(
            "ALTER TABLE public.operator ADD CONSTRAINT bait_deferred_creator"
                + " FOREIGN KEY (created_by) REFERENCES public.operator (id)"
                + " DEFERRABLE INITIALLY DEFERRED");
        statement.execute(
            "CREATE FUNCTION public.bait_deferred_check() RETURNS trigger LANGUAGE plpgsql"
                + " AS $$ BEGIN RETURN NULL; END $$");
        statement.execute(
            "CREATE CONSTRAINT TRIGGER bait_deferred_trigger AFTER INSERT ON public.organization"
                + " DEFERRABLE INITIALLY IMMEDIATE FOR EACH ROW"
                + " EXECUTE FUNCTION public.bait_deferred_check()");

        assertThat(deferrableConstraints(admin))
            .containsExactlyInAnyOrder(
                "public.audit_event.audit_event_head_covers initially deferred",
                "public.operator.bait_deferred_creator initially deferred",
                "public.organization.bait_deferred_trigger initially immediate");
      } finally {
        admin.rollback();
      }
    }
  }

  // Papéis

  @ParameterizedTest
  @ValueSource(
      strings = {"app_api", "app_worker", "app_seal", "app_validator", "app_ops", "app_migrator"})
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
            "app_api", "app_worker", "app_seal", "app_validator", OPS, MIGRATOR, BOOTSTRAP, QUEUE);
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
  void queueRoleCannotLoginNorBypassRowLevelSecurityNorAdministerTheCluster() throws SQLException {
    RoleAttributes attributes = roles().get(QUEUE);

    assertThat(attributes).isNotNull();
    assertThat(attributes.canLogin()).isFalse();
    assertThat(attributes.bypassRls()).isFalse();
    assertThat(attributes.superuser()).isFalse();
    assertThat(attributes.createRole()).isFalse();
    assertThat(attributes.createDb()).isFalse();
    assertThat(attributes.replication()).isFalse();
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
        statement.execute("GRANT app_queue TO app_worker");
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

        // A checagem segue a herança: app_seal chega ao app_bootstrap pelo app_migrator, e
        // app_worker chega ao bait_bypass pelo bait_group.
        assertThat(rolesThatReachPrivilegedRoles(admin))
            .containsExactly(
                "app_api -> app_bootstrap",
                "app_api -> bait_owner",
                "app_migrator -> app_bootstrap",
                "app_seal -> app_bootstrap",
                "app_seal -> app_migrator",
                "app_worker -> app_queue",
                "app_worker -> bait_bypass");
      } finally {
        admin.rollback();
      }
    }
  }

  /**
   * Pelo administrador que migrou, dono do banco, o papel chega ao {@code pg_database_owner}, dono
   * do schema public, e aos três donos de objeto de que o administrador é membro.
   */
  @Test
  void membershipCheckPointsToTheMigratingAdministrator() throws SQLException {
    String administrator = database.migrationUser();
    try (Connection admin = database.admin()) {
      admin.setAutoCommit(false);
      try (Statement statement = admin.createStatement()) {
        // Sem ser superusuário, o administrador recebe do PostgreSQL o ADMIN de cada papel que
        // cria, e a filiação inversa seria circular.
        statement.execute("REVOKE app_validator FROM " + administrator);
        statement.execute("GRANT " + administrator + " TO app_validator");

        assertThat(rolesThatReachPrivilegedRoles(admin))
            .containsExactly(
                "app_validator -> app_bootstrap",
                "app_validator -> app_migrator",
                "app_validator -> app_queue",
                "app_validator -> " + administrator,
                "app_validator -> pg_database_owner");
      } finally {
        admin.rollback();
      }
    }
  }

  /** A filiação direta de cada papel é a da lista do código, que a migração também confere. */
  @Test
  void everyRoleHasExactlyTheExpectedMemberships() throws SQLException {
    try (Connection admin = database.admin()) {
      assertThat(RoleCatalog.membershipDifferences(admin, "app_")).isEmpty();

      admin.setAutoCommit(false);
      try (Statement statement = admin.createStatement()) {
        statement.execute("GRANT app_validator TO app_ops");
        statement.execute("GRANT pg_monitor TO app_worker");
        statement.execute("CREATE ROLE app_unlisted");

        assertThat(RoleCatalog.membershipDifferences(admin, "app_"))
            .containsExactly(
                "app_ops é membro de app_validator",
                "app_unlisted não está na lista",
                "app_worker é membro de pg_monitor");
      } finally {
        admin.rollback();
      }
    }
  }

  /**
   * Só o administrador que migra é membro do dono das tabelas e dos dois donos de função, com
   * {@code SET} e {@code INHERIT}: as migrações trocam o dono de uma função e depois dão e tiram o
   * {@code EXECUTE} dela, o que pede agir como o novo dono. Um membro a mais aparece.
   */
  @Test
  void onlyTheMigratingAdministratorIsAMemberOfTheOwnerRoles() throws SQLException {
    String administrator = database.migrationUser();
    try (Connection admin = database.admin()) {
      assertThat(RoleCatalog.membersOf(admin, administrator, "app_"))
          .containsExactly(
              "app_bootstrap <- " + administrator + " set=true inherit=true admin=false",
              "app_migrator <- " + administrator + " set=true inherit=true admin=false",
              "app_queue <- " + administrator + " set=true inherit=true admin=false");

      admin.setAutoCommit(false);
      try (Statement statement = admin.createStatement()) {
        statement.execute("CREATE ROLE bait_member");
        statement.execute("GRANT app_queue, app_api TO bait_member WITH SET FALSE, INHERIT FALSE");

        assertThat(RoleCatalog.membersOf(admin, administrator, "app_"))
            .filteredOn(member -> !member.contains("<- " + administrator))
            .containsExactly(
                "app_api <- bait_member set=false inherit=false admin=false",
                "app_queue <- bait_member set=false inherit=false admin=false");
      } finally {
        admin.rollback();
      }
    }
  }

  /** O PostgreSQL exige do novo dono de uma função o CREATE no schema; nenhum outro papel o tem. */
  @Test
  void onlyTheOwnerRolesCreateInThePublicSchema() throws SQLException {
    try (Connection admin = database.admin()) {
      assertThat(RoleCatalog.creatorsInPublicSchema(admin, "app_"))
          .containsExactly("app_bootstrap", "app_migrator", "app_queue");
    }
  }

  /**
   * Dono do banco sem atributo nenhum e sem ser dono de objeto da aplicação: o schema public passa
   * ao app_migrator, então só a regra do {@code datdba} aponta o papel. O dono do banco cria
   * schemas e conecta quando o CONNECT de PUBLIC é revogado.
   */
  @Test
  void membershipCheckPointsToTheOwnerOfTheCurrentDatabase() throws SQLException {
    try (Connection admin = database.admin()) {
      assertThat(rolesThatReachPrivilegedRoles(admin)).isEmpty();

      admin.setAutoCommit(false);
      try (Statement statement = admin.createStatement()) {
        statement.execute("CREATE ROLE bait_database_owner NOLOGIN");
        statement.execute(
            "ALTER DATABASE " + POSTGRES.getDatabaseName() + " OWNER TO bait_database_owner");
        statement.execute("GRANT bait_database_owner TO app_api");
        statement.execute("ALTER SCHEMA public OWNER TO app_migrator");

        assertThat(rolesThatReachPrivilegedRoles(admin))
            .containsExactly("app_api -> bait_database_owner");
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
   * Muda o estado do cluster (papéis app_api e app_bootstrap) durante o teste e o restaura no fim.
   * Os testes desta classe rodam em sequência, que é o padrão do JUnit.
   */
  @Test
  void migrationAppliesToASecondDatabaseOfTheSameClusterAndAddsTheMissingAttributes()
      throws SQLException {
    String secondUrl = database.createDatabase("okei_second");
    try (Connection admin = database.admin();
        Statement statement = admin.createStatement()) {
      statement.execute("ALTER ROLE app_api NOLOGIN");
      statement.execute("ALTER ROLE app_bootstrap NOBYPASSRLS");
    }

    try {
      database.migrateDatabase(secondUrl);

      assertThat(roles().get("app_api").canLogin()).isTrue();
      assertThat(roles().get("app_bootstrap").bypassRls()).isTrue();
      try (Connection second =
          DriverManager.getConnection(secondUrl, POSTGRES.getUsername(), POSTGRES.getPassword())) {
        assertThat(
                strings(
                    second,
                    "SELECT p.oid::regprocedure::text FROM pg_catalog.pg_proc p"
                        + " WHERE p.proname = 'open_tenant_context'"))
            .containsExactly("open_tenant_context(text,text,uuid,uuid)");
        assertThat(
                strings(
                    second,
                    "SELECT p.oid::regprocedure::text || ' ' || r.rolname"
                        + " FROM pg_catalog.pg_proc p"
                        + " JOIN pg_catalog.pg_roles r ON r.oid = p.proowner"
                        + " WHERE p.prosecdef ORDER BY 1"))
            .containsExactly(
                "claim_jobs(text,integer,interval) app_bootstrap",
                "complete_job(uuid,uuid,timestamp with time zone) app_queue",
                "event_hash_at(text,text[],uuid[],bigint[]) app_bootstrap",
                "fail_job(uuid,uuid,timestamp with time zone,text) app_queue",
                "list_advanced_heads(text) app_bootstrap",
                "list_destroyed_key_events(uuid,integer) app_bootstrap",
                "release_job(uuid,uuid) app_queue",
                "reschedule_job(uuid,uuid,interval,text) app_queue",
                "resolve_credential(text) app_bootstrap");
        assertThat(tenantTablesWithoutForcedRls(second)).isEmpty();
      }
    } finally {
      try (Connection admin = database.admin();
          Statement statement = admin.createStatement()) {
        statement.execute("ALTER ROLE app_api LOGIN");
        statement.execute("ALTER ROLE app_bootstrap BYPASSRLS");
      }
    }
  }

  /** O atributo dado a mais depois da primeira cadeia para a do segundo banco, sem ser tirado. */
  @Test
  void migrationOfASecondDatabaseRefusesARoleThatGainedAnAttribute() throws SQLException {
    String url = database.createDatabase("okei_refused");
    try (Connection admin = database.admin();
        Statement statement = admin.createStatement()) {
      statement.execute("ALTER ROLE app_api BYPASSRLS");
      try {
        assertThatThrownBy(() -> database.migrateDatabase(url))
            .hasMessageContaining("role app_api has the BYPASSRLS attribute; remove it");
        assertThat(roles().get("app_api").bypassRls()).isTrue();
      } finally {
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
      assertThat(canExecute(admin, OPS)).isTrue();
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
