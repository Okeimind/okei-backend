package io.github.okeimind.db;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Exercita a função {@code open_tenant_context} e a política padrão de tenant sobre uma tabela-isca
 * com RLS forçado, conectando com os papéis de runtime.
 */
@Testcontainers
class TenantContextFunctionIT {

  private static final String PRODUCTION = "production";
  private static final String SANDBOX = "sandbox";

  @Container private static final PostgreSQLContainer POSTGRES = MigratedPostgres.newContainer();

  private static MigratedPostgres database;

  // Dados gerados a cada execução: duas organizações, contas irmãs e um ambiente de sandbox.
  private static final UUID ORG_A = UUID.randomUUID();
  private static final UUID ORG_B = UUID.randomUUID();
  private static final UUID ACCOUNT_A1 = UUID.randomUUID();
  private static final UUID ACCOUNT_A2 = UUID.randomUUID();
  private static final UUID ACCOUNT_A3_SANDBOX = UUID.randomUUID();
  private static final UUID ACCOUNT_B1 = UUID.randomUUID();

  @BeforeAll
  static void createBaitTable() throws Exception {
    database = MigratedPostgres.migrate(POSTGRES);
    try (Connection admin = database.admin();
        Statement statement = admin.createStatement()) {
      statement.execute(resource("/db/tenant_bait.sql"));
    }
    insertAsAdmin(ORG_A, ACCOUNT_A1, PRODUCTION, "a1-first");
    insertAsAdmin(ORG_A, ACCOUNT_A1, PRODUCTION, "a1-second");
    insertAsAdmin(ORG_A, ACCOUNT_A2, PRODUCTION, "a2");
    insertAsAdmin(ORG_A, ACCOUNT_A3_SANDBOX, SANDBOX, "a3-sandbox");
    insertAsAdmin(ORG_B, ACCOUNT_B1, PRODUCTION, "b1");
  }

  // Sem contexto: zero linhas, sem erro

  @ParameterizedTest
  @ValueSource(strings = {"app_api", "app_worker", "app_seal"})
  void transactionWithoutContextSeesNoRows(String role) throws SQLException {
    try (Connection connection = database.connectAs(role)) {
      connection.setAutoCommit(false);

      assertThat(visibleLabels(connection)).isEmpty();

      connection.rollback();
    }
  }

  static Stream<Arguments> incompleteContexts() {
    String orgA = ORG_A.toString();
    String accountA1 = ACCOUNT_A1.toString();
    return Stream.of(
        Arguments.of(
            "sem app.scope",
            Map.of("app.env", PRODUCTION, "app.org_id", orgA, "app.account_id", accountA1)),
        Arguments.of(
            "sem app.env",
            Map.of("app.scope", "account", "app.org_id", orgA, "app.account_id", accountA1)),
        Arguments.of(
            "sem app.org_id",
            Map.of("app.scope", "account", "app.env", PRODUCTION, "app.account_id", accountA1)),
        Arguments.of(
            "escopo account sem app.account_id",
            Map.of("app.scope", "account", "app.env", PRODUCTION, "app.org_id", orgA)),
        Arguments.of(
            "escopo account com app.account_id vazio",
            Map.of(
                "app.scope",
                "account",
                "app.env",
                PRODUCTION,
                "app.org_id",
                orgA,
                "app.account_id",
                "")),
        Arguments.of(
            "escopo desconhecido",
            Map.of("app.scope", "all", "app.env", PRODUCTION, "app.org_id", orgA)),
        Arguments.of(
            "todas vazias",
            Map.of("app.scope", "", "app.env", "", "app.org_id", "", "app.account_id", "")));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("incompleteContexts")
  void incompleteContextSeesNoRows(String description, Map<String, String> variables)
      throws SQLException {
    try (Connection connection = database.connectAs("app_api")) {
      connection.setAutoCommit(false);
      // Com a marca da transação certa, a falta vem só das variáveis do caso.
      markCurrentTransaction(connection);
      setLocal(connection, variables);

      assertThat(visibleLabels(connection)).isEmpty();

      connection.rollback();
    }
  }

  @Test
  void completeContextSetDirectlyAndMarkedWithTheCurrentTransactionSeesTheAccountRows()
      throws SQLException {
    try (Connection connection = database.connectAs("app_api")) {
      connection.setAutoCommit(false);
      setLocal(connection, accountA1Context());
      markCurrentTransaction(connection);

      assertThat(visibleLabels(connection)).containsExactly("a1-first", "a1-second");

      connection.rollback();
    }
  }

  @Test
  void completeContextWithoutTheTransactionMarkSeesNoRows() throws SQLException {
    try (Connection connection = database.connectAs("app_api")) {
      connection.setAutoCommit(false);
      setLocal(connection, accountA1Context());

      assertThat(visibleLabels(connection)).isEmpty();

      connection.rollback();
    }
  }

  @Test
  void completeContextMarkedWithAnotherTransactionSeesNoRows() throws SQLException {
    try (Connection connection = database.connectAs("app_api")) {
      connection.setAutoCommit(false);
      String previousTransaction = currentTransactionId(connection);
      connection.commit();

      setLocal(connection, accountA1Context());
      setLocal(connection, Map.of("app.xact_id", previousTransaction));
      currentTransactionId(connection);

      assertThat(visibleLabels(connection)).isEmpty();

      connection.rollback();
    }
  }

  // Escopos

  @Test
  void accountScopeSeesOnlyItsOwnAccount() throws SQLException {
    assertThat(labelsIn("account", PRODUCTION, ORG_A, ACCOUNT_A1))
        .containsExactly("a1-first", "a1-second");
  }

  @Test
  void siblingAccountsDoNotSeeEachOther() throws SQLException {
    assertThat(labelsIn("account", PRODUCTION, ORG_A, ACCOUNT_A2)).containsExactly("a2");
    assertThat(labelsIn("account", PRODUCTION, ORG_A, ACCOUNT_A1)).doesNotContain("a2");
  }

  @Test
  void orgScopeSeesTheOrganizationAccountsInItsEnvironment() throws SQLException {
    assertThat(labelsIn("org", PRODUCTION, ORG_A, null))
        .containsExactly("a1-first", "a1-second", "a2");
    assertThat(labelsIn("org", SANDBOX, ORG_A, null)).containsExactly("a3-sandbox");
    assertThat(labelsIn("org", PRODUCTION, ORG_B, null)).containsExactly("b1");
  }

  @Test
  void accountOfAnotherOrganizationOrEnvironmentSeesNothing() throws SQLException {
    assertThat(labelsIn("account", PRODUCTION, ORG_B, ACCOUNT_A1)).isEmpty();
    assertThat(labelsIn("account", SANDBOX, ORG_A, ACCOUNT_A1)).isEmpty();
  }

  @Test
  void orgScopeAfterAccountScopeInTheSameTransactionDropsTheAccount() throws SQLException {
    try (Connection connection = database.connectAs("app_worker")) {
      connection.setAutoCommit(false);
      openContext(connection, "account", PRODUCTION, ORG_A, ACCOUNT_A1);
      openContext(connection, "org", PRODUCTION, ORG_A, null);

      assertThat(setting(connection, "app.scope")).isEqualTo("org");
      assertThat(setting(connection, "app.account_id")).isEmpty();
      assertThat(visibleLabels(connection)).containsExactly("a1-first", "a1-second", "a2");

      connection.rollback();
    }
  }

  @Test
  void writesOutsideTheContextAreRejected() throws SQLException {
    try (Connection connection = database.connectAs("app_api")) {
      connection.setAutoCommit(false);
      openContext(connection, "account", PRODUCTION, ORG_A, ACCOUNT_A1);

      insert(connection, ORG_A, ACCOUNT_A1, PRODUCTION, "a1-new");
      assertThat(visibleLabels(connection)).contains("a1-new");
      assertThatThrownBy(() -> insert(connection, ORG_A, ACCOUNT_A2, PRODUCTION, "a2-new"))
          .isInstanceOf(SQLException.class)
          .extracting(error -> ((SQLException) error).getSQLState())
          .isEqualTo("42501");

      connection.rollback();
    }
  }

  @Test
  void updateCannotMoveARowToAnotherAccount() throws SQLException {
    try (Connection connection = database.connectAs("app_api")) {
      connection.setAutoCommit(false);
      openContext(connection, "account", PRODUCTION, ORG_A, ACCOUNT_A1);

      assertThatThrownBy(() ->
              update(connection, "UPDATE rls_test.tenant_bait SET account_id = ?", ACCOUNT_A2))
          .isInstanceOf(SQLException.class)
          .extracting(error -> ((SQLException) error).getSQLState())
          .isEqualTo("42501");

      connection.rollback();
    }
  }

  @Test
  void updateAndDeleteDoNotReachRowsOfAnotherAccount() throws SQLException {
    try (Connection connection = database.connectAs("app_api")) {
      connection.setAutoCommit(false);
      openContext(connection, "account", PRODUCTION, ORG_A, ACCOUNT_A2);

      assertThat(
              update(
                  connection,
                  "UPDATE rls_test.tenant_bait SET label = 'x' WHERE account_id = ?",
                  ACCOUNT_A1))
          .isZero();
      assertThat(
              update(
                  connection, "DELETE FROM rls_test.tenant_bait WHERE account_id = ?", ACCOUNT_A1))
          .isZero();

      connection.rollback();
    }
    assertThat(labelsIn("account", PRODUCTION, ORG_A, ACCOUNT_A1))
        .containsExactly("a1-first", "a1-second");
  }

  // Conexão reaproveitada do pool

  @Test
  void reusedPoolConnectionWithoutContextSeesNoRows() throws SQLException {
    try (HikariDataSource pool = singleConnectionPool("app_api")) {
      int firstBackend;
      try (Connection connection = pool.getConnection()) {
        openContext(connection, "account", PRODUCTION, ORG_A, ACCOUNT_A1);
        assertThat(visibleLabels(connection)).containsExactly("a1-first", "a1-second");
        firstBackend = backendPid(connection);
        connection.commit();
      }

      try (Connection connection = pool.getConnection()) {
        assertThat(backendPid(connection)).isEqualTo(firstBackend);
        assertThat(setting(connection, "app.scope")).isEmpty();
        assertThat(setting(connection, "app.org_id")).isEmpty();
        assertThat(visibleLabels(connection)).isEmpty();
        connection.commit();
      }

      try (Connection connection = pool.getConnection()) {
        openContext(connection, "org", PRODUCTION, ORG_A, null);
        assertThat(visibleLabels(connection)).hasSize(3);
        connection.rollback();
      }

      try (Connection connection = pool.getConnection()) {
        assertThat(backendPid(connection)).isEqualTo(firstBackend);
        assertThat(visibleLabels(connection)).isEmpty();
        connection.rollback();
      }
    }
  }

  // Variáveis gravadas na sessão, fora da função

  /**
   * Um papel de runtime grava app.* em nível de sessão, que sobrevive ao COMMIT e volta na conexão
   * reaproveitada. A marca da transação faz a transação seguinte ignorar esses valores.
   */
  @Test
  void sessionLevelTenantVariablesAreIgnoredInTheNextTransactionOfAReusedConnection()
      throws SQLException {
    try (HikariDataSource pool = singleConnectionPool("app_api")) {
      int firstBackend;
      try (Connection connection = pool.getConnection();
          Statement statement = connection.createStatement()) {
        statement.execute("SET app.scope = 'org'");
        statement.execute("SET app.env = '" + PRODUCTION + "'");
        statement.execute("SET app.org_id = '" + ORG_B + "'");
        statement.execute("SELECT set_config('app.xact_id', pg_current_xact_id()::text, false)");
        openContext(connection, "account", PRODUCTION, ORG_A, ACCOUNT_A1);
        assertThat(visibleLabels(connection)).containsExactly("a1-first", "a1-second");
        firstBackend = backendPid(connection);
        connection.commit();
      }

      try (Connection connection = pool.getConnection()) {
        assertThat(backendPid(connection)).isEqualTo(firstBackend);
        assertThat(setting(connection, "app.scope")).isEqualTo("org");
        assertThat(setting(connection, "app.org_id")).isEqualTo(ORG_B.toString());
        assertThat(setting(connection, "app.xact_id")).isNotEmpty();

        assertThat(visibleLabels(connection)).isEmpty();
        currentTransactionId(connection);
        assertThat(visibleLabels(connection)).isEmpty();
        assertThatThrownBy(() -> insert(connection, ORG_B, ACCOUNT_B1, PRODUCTION, "b1-new"))
            .isInstanceOf(SQLException.class)
            .extracting(error -> ((SQLException) error).getSQLState())
            .isEqualTo("42501");
        connection.rollback();
      }

      try (Connection connection = pool.getConnection()) {
        assertThat(backendPid(connection)).isEqualTo(firstBackend);
        assertThat(setting(connection, "app.org_id")).isEqualTo(ORG_B.toString());
        assertThat(visibleLabels(connection)).isEmpty();
        connection.rollback();
      }
    }
  }

  // Combinações inválidas

  static Stream<Arguments> invalidCombinations() {
    return Stream.of(
        Arguments.of("escopo desconhecido", "all", PRODUCTION, ORG_A, null),
        Arguments.of("escopo vazio", "", PRODUCTION, ORG_A, null),
        Arguments.of("escopo nulo", null, PRODUCTION, ORG_A, null),
        Arguments.of("ambiente desconhecido", "org", "staging", ORG_A, null),
        Arguments.of("ambiente nulo", "account", null, ORG_A, ACCOUNT_A1),
        Arguments.of("organização nula", "org", PRODUCTION, null, null),
        Arguments.of("escopo account sem conta", "account", PRODUCTION, ORG_A, null),
        Arguments.of("escopo org com conta", "org", PRODUCTION, ORG_A, ACCOUNT_A1));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("invalidCombinations")
  void invalidCombinationIsRefused(
      String description,
      @Nullable String scope,
      @Nullable String environment,
      @Nullable UUID organizationId,
      @Nullable UUID accountId)
      throws SQLException {
    try (Connection connection = database.connectAs("app_api")) {
      connection.setAutoCommit(false);

      assertThatThrownBy(
              () -> openContext(connection, scope, environment, organizationId, accountId))
          .isInstanceOf(SQLException.class)
          .satisfies(error -> {
            SQLException sqlError = (SQLException) error;
            assertThat(sqlError.getSQLState()).isEqualTo("TC001");
            assertThat(sqlError.getMessage())
                .doesNotContain(ORG_A.toString())
                .doesNotContain(ACCOUNT_A1.toString());
          });

      connection.rollback();
    }
  }

  // Apoio

  private static List<String> labelsIn(
      String scope, String environment, UUID organizationId, @Nullable UUID accountId)
      throws SQLException {
    try (Connection connection = database.connectAs("app_api")) {
      connection.setAutoCommit(false);
      openContext(connection, scope, environment, organizationId, accountId);
      List<String> labels = visibleLabels(connection);
      connection.rollback();
      return labels;
    }
  }

  private static void openContext(
      Connection connection,
      @Nullable String scope,
      @Nullable String environment,
      @Nullable UUID organizationId,
      @Nullable UUID accountId)
      throws SQLException {
    try (PreparedStatement statement =
        connection.prepareStatement("SELECT open_tenant_context(?, ?, ?, ?)")) {
      statement.setString(1, scope);
      statement.setString(2, environment);
      statement.setObject(3, organizationId, Types.OTHER);
      statement.setObject(4, accountId, Types.OTHER);
      statement.execute();
    }
  }

  private static Map<String, String> accountA1Context() {
    return Map.of(
        "app.scope",
        "account",
        "app.env",
        PRODUCTION,
        "app.org_id",
        ORG_A.toString(),
        "app.account_id",
        ACCOUNT_A1.toString());
  }

  /** Grava em app.xact_id o id da transação corrente, como faz open_tenant_context. */
  private static void markCurrentTransaction(Connection connection) throws SQLException {
    setLocal(connection, Map.of("app.xact_id", currentTransactionId(connection)));
  }

  /** Id da transação corrente; atribui um se a transação ainda não tem. */
  private static String currentTransactionId(Connection connection) throws SQLException {
    try (Statement statement = connection.createStatement();
        ResultSet result = statement.executeQuery("SELECT pg_current_xact_id()::text")) {
      result.next();
      return result.getString(1);
    }
  }

  private static void setLocal(Connection connection, Map<String, String> variables)
      throws SQLException {
    try (PreparedStatement statement =
        connection.prepareStatement("SELECT set_config(?, ?, true)")) {
      for (Map.Entry<String, String> variable : variables.entrySet()) {
        statement.setString(1, variable.getKey());
        statement.setString(2, variable.getValue());
        statement.execute();
      }
    }
  }

  private static String setting(Connection connection, String name) throws SQLException {
    try (PreparedStatement statement =
        connection.prepareStatement("SELECT coalesce(current_setting(?, true), '')")) {
      statement.setString(1, name);
      try (ResultSet result = statement.executeQuery()) {
        result.next();
        return result.getString(1);
      }
    }
  }

  private static List<String> visibleLabels(Connection connection) throws SQLException {
    List<String> labels = new ArrayList<>();
    try (Statement statement = connection.createStatement();
        ResultSet result =
            statement.executeQuery("SELECT label FROM rls_test.tenant_bait ORDER BY label")) {
      while (result.next()) {
        labels.add(result.getString(1));
      }
    }
    return labels;
  }

  private static int update(Connection connection, String sql, UUID parameter) throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setObject(1, parameter);
      return statement.executeUpdate();
    }
  }

  private static int backendPid(Connection connection) throws SQLException {
    try (Statement statement = connection.createStatement();
        ResultSet result = statement.executeQuery("SELECT pg_backend_pid()")) {
      result.next();
      return result.getInt(1);
    }
  }

  private static void insert(
      Connection connection, UUID organizationId, UUID accountId, String environment, String label)
      throws SQLException {
    try (PreparedStatement statement =
        connection.prepareStatement(
            "INSERT INTO rls_test.tenant_bait"
                + " (id, organization_id, account_id, environment, label)"
                + " VALUES (?, ?, ?, ?, ?)")) {
      statement.setObject(1, UUID.randomUUID());
      statement.setObject(2, organizationId);
      statement.setObject(3, accountId);
      statement.setString(4, environment);
      statement.setString(5, label);
      statement.executeUpdate();
    }
  }

  private static void insertAsAdmin(
      UUID organizationId, UUID accountId, String environment, String label) throws SQLException {
    try (Connection admin = database.admin()) {
      insert(admin, organizationId, accountId, environment, label);
    }
  }

  private static HikariDataSource singleConnectionPool(String role) throws SQLException {
    HikariConfig config = new HikariConfig();
    config.setJdbcUrl(POSTGRES.getJdbcUrl());
    config.setUsername(role);
    config.setPassword(database.passwordOf(role));
    config.setMaximumPoolSize(1);
    config.setMinimumIdle(1);
    config.setAutoCommit(false);
    return new HikariDataSource(config);
  }

  private static String resource(String path) throws IOException {
    try (InputStream in = TenantContextFunctionIT.class.getResourceAsStream(path)) {
      if (in == null) {
        throw new IOException("Recurso de teste ausente: " + path);
      }
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
  }
}
