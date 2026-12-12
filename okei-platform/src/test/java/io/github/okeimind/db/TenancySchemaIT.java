package io.github.okeimind.db;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.shared.UuidV7Generator;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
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
 * Exercita as tabelas {@code organization} e {@code account}: isolamento entre organizações, contas
 * irmãs e ambientes, contexto ausente ou incompleto, escrita fora do contexto, restrições das
 * colunas e a chave estrangeira composta de {@code job} para {@code account}.
 *
 * <p>Os dados são gravados pelo administrador do banco. As leituras rodam como cada papel de
 * runtime. Os papéis de runtime não têm {@code INSERT} nas duas tabelas; para exercitar o {@code
 * WITH CHECK}, o teste concede o {@code INSERT} numa transação desfeita e troca para o papel.
 */
@Testcontainers
class TenancySchemaIT {

  private static final String PRODUCTION = "production";
  private static final String SANDBOX = "sandbox";
  private static final String RLS_REFUSED = "42501 rls";
  private static final String DUPLICATE = "23505";
  private static final String INSERTED = "inserted";

  private static final String ORGANIZATIONS = "SELECT name FROM public.organization ORDER BY name";
  private static final String ACCOUNTS = "SELECT name FROM public.account ORDER BY name";
  private static final String BAIT = "SELECT label FROM rls_test.tenant_bait ORDER BY label";

  @Container private static final PostgreSQLContainer POSTGRES = MigratedPostgres.newContainer();

  private static final Clock CLOCK =
      Clock.fixed(Instant.parse("2026-03-02T12:00:00Z"), ZoneOffset.UTC);
  private static final UuidV7Generator IDS = new UuidV7Generator(CLOCK);

  // Duas organizações; X tem duas contas irmãs de produção e uma de sandbox.
  private static final UUID ORG_X = IDS.next();
  private static final UUID ORG_Y = IDS.next();
  private static final UUID X_PROD_A = IDS.next();
  private static final UUID X_PROD_B = IDS.next();
  private static final UUID X_SANDBOX = IDS.next();
  private static final UUID Y_PROD = IDS.next();

  private static MigratedPostgres database;

  @BeforeAll
  static void createTenants() throws Exception {
    database = MigratedPostgres.migrate(POSTGRES);
    try (Connection admin = database.admin();
        Statement statement = admin.createStatement()) {
      Instant now = CLOCK.instant();
      TenantFixtures.createOrganization(admin, ORG_X, "org-x", now);
      TenantFixtures.createOrganization(admin, ORG_Y, "org-y", now);
      TenantFixtures.createAccount(admin, X_PROD_A, ORG_X, PRODUCTION, "x-prod-a", now);
      TenantFixtures.createAccount(admin, X_PROD_B, ORG_X, PRODUCTION, "x-prod-b", now);
      TenantFixtures.createAccount(admin, X_SANDBOX, ORG_X, SANDBOX, "x-sandbox", now);
      TenantFixtures.createAccount(admin, Y_PROD, ORG_Y, PRODUCTION, "y-prod", now);

      // Tabela-isca de tenant no padrão, com a chave composta para account.
      statement.execute(resource("/db/tenant_bait.sql"));
      statement.execute(
          "ALTER TABLE rls_test.tenant_bait ADD FOREIGN KEY (account_id, organization_id,"
              + " environment) REFERENCES public.account (id, organization_id, environment)");
      insertBait(admin, ORG_X, X_PROD_A, PRODUCTION, "x-prod-a");
      insertBait(admin, ORG_X, X_PROD_B, PRODUCTION, "x-prod-b");
      insertBait(admin, ORG_X, X_SANDBOX, SANDBOX, "x-sandbox");
      insertBait(admin, ORG_Y, Y_PROD, PRODUCTION, "y-prod");
    }
  }

  // Sem contexto ou com contexto incompleto

  @ParameterizedTest
  @ValueSource(strings = {"app_api", "app_worker", "app_seal"})
  void transactionWithoutContextSeesNoOrganizationNorAccount(String role) throws SQLException {
    try (Connection connection = database.connectAs(role)) {
      connection.setAutoCommit(false);

      assertThat(strings(connection, ORGANIZATIONS)).isEmpty();
      assertThat(strings(connection, ACCOUNTS)).isEmpty();

      connection.rollback();
    }
  }

  static Stream<Arguments> incompleteContexts() {
    Map<String, Map<String, String>> contexts = new LinkedHashMap<>();
    contexts.put("sem app.scope", variables(null, PRODUCTION, ORG_X, X_PROD_A));
    contexts.put(
        "escopo account sem app.account_id", variables("account", PRODUCTION, ORG_X, null));
    contexts.put("escopo org sem app.env", variables("org", null, ORG_X, null));
    contexts.put("escopo account sem app.env", variables("account", null, ORG_X, X_PROD_A));
    contexts.put("escopo org sem app.org_id", variables("org", PRODUCTION, null, null));
    contexts.put("escopo account sem app.org_id", variables("account", PRODUCTION, null, X_PROD_A));
    List<Arguments> arguments = new ArrayList<>();
    for (String role : List.of("app_api", "app_worker", "app_seal")) {
      contexts.forEach(
          (description, variables) -> arguments.add(Arguments.of(role, description, variables)));
    }
    return arguments.stream();
  }

  @ParameterizedTest(name = "{0}, {1}")
  @MethodSource("incompleteContexts")
  void incompleteContextSeesNoOrganizationNorAccount(
      String role, String description, Map<String, String> variables) throws SQLException {
    try (Connection connection = database.connectAs(role)) {
      connection.setAutoCommit(false);
      // Com a marca da transação certa, a falta vem só das variáveis do caso.
      markCurrentTransaction(connection);
      setLocal(connection, variables);

      assertThat(strings(connection, ORGANIZATIONS)).isEmpty();
      assertThat(strings(connection, ACCOUNTS)).isEmpty();

      connection.rollback();
    }
  }

  @ParameterizedTest(name = "{0}, {1}")
  @MethodSource("incompleteContexts")
  void insertWithIncompleteContextIsRefusedByThePolicy(
      String role, String description, Map<String, String> variables) throws SQLException {
    Context context =
        connection -> {
          markCurrentTransaction(connection);
          setLocal(connection, variables);
        };

    // Com o contexto completo, as duas linhas passariam pela política e bateriam na chave
    // primária (ver completeContextLetsTheRowsReachTheTableConstraints).
    assertThat(insertAs(role, context, organizationRow(ORG_X))).isEqualTo(RLS_REFUSED);
    assertThat(insertAs(role, context, accountRow(X_PROD_A, ORG_X, PRODUCTION)))
        .isEqualTo(RLS_REFUSED);
  }

  @ParameterizedTest
  @ValueSource(strings = {"app_api", "app_worker", "app_seal"})
  void completeContextLetsTheRowsReachTheTableConstraints(String role) throws SQLException {
    Context orgScope = connection -> openContext(connection, "org", PRODUCTION, ORG_X, null);
    Context accountScope =
        connection -> openContext(connection, "account", PRODUCTION, ORG_X, X_PROD_A);

    assertThat(insertAs(role, orgScope, organizationRow(ORG_X))).isEqualTo(DUPLICATE);
    assertThat(insertAs(role, orgScope, accountRow(X_PROD_A, ORG_X, PRODUCTION)))
        .isEqualTo(DUPLICATE);
    assertThat(insertAs(role, accountScope, accountRow(X_PROD_A, ORG_X, PRODUCTION)))
        .isEqualTo(DUPLICATE);
    assertThat(insertAs(role, orgScope, accountRow(IDS.next(), ORG_X, PRODUCTION)))
        .isEqualTo(INSERTED);
  }

  @ParameterizedTest
  @ValueSource(strings = {"app_api", "app_worker", "app_seal"})
  void runtimeRolesOnlyReadOrganizationAndAccount(String role) throws SQLException {
    try (Connection connection = database.connectAs(role)) {
      connection.setAutoCommit(false);
      openContext(connection, "org", PRODUCTION, ORG_X, null);
      assertThatThrownBy(() -> execute(connection, accountRow(IDS.next(), ORG_X, PRODUCTION)))
          .isInstanceOf(SQLException.class)
          .hasMessageContaining("permission denied");
      connection.rollback();
    }
  }

  // Contas irmãs

  @ParameterizedTest
  @ValueSource(strings = {"app_api", "app_worker", "app_seal"})
  void accountScopeSeesOnlyItsOwnAccountAndNoOrganization(String role) throws SQLException {
    try (Connection connection = database.connectAs(role)) {
      connection.setAutoCommit(false);
      openContext(connection, "account", PRODUCTION, ORG_X, X_PROD_A);

      assertThat(strings(connection, ACCOUNTS)).containsExactly("x-prod-a");
      assertThat(strings(connection, ORGANIZATIONS)).isEmpty();
      assertThat(strings(connection, "SELECT count(*)::text FROM public.organization"))
          .containsExactly("0");
      assertThat(
              strings(
                  connection,
                  "SELECT count(*)::text FROM public.organization WHERE id = '" + ORG_X + "'"))
          .containsExactly("0");

      connection.rollback();
    }
  }

  @Test
  void siblingAccountsDoNotSeeEachOther() throws SQLException {
    assertThat(readAs("app_api", "account", PRODUCTION, ORG_X, X_PROD_B, ACCOUNTS))
        .containsExactly("x-prod-b");
    assertThat(readAs("app_api", "account", PRODUCTION, ORG_X, X_PROD_A, BAIT))
        .containsExactly("x-prod-a");
  }

  @ParameterizedTest
  @ValueSource(strings = {"app_api", "app_worker", "app_seal"})
  void orgScopeSeesBothSiblingsAndOnlyItsOwnOrganization(String role) throws SQLException {
    assertThat(readAs(role, "org", PRODUCTION, ORG_X, null, ACCOUNTS))
        .containsExactly("x-prod-a", "x-prod-b");
    assertThat(readAs(role, "org", PRODUCTION, ORG_X, null, ORGANIZATIONS))
        .containsExactly("org-x");
    assertThat(readAs(role, "org", PRODUCTION, ORG_Y, null, ORGANIZATIONS))
        .containsExactly("org-y");
  }

  @Test
  void accountScopeCannotWriteTheSiblingAccount() throws SQLException {
    Context accountA =
        connection -> openContext(connection, "account", PRODUCTION, ORG_X, X_PROD_A);

    assertThat(insertAs("app_api", accountA, accountRow(X_PROD_B, ORG_X, PRODUCTION)))
        .isEqualTo(RLS_REFUSED);
    assertThat(insertAs("app_api", accountA, accountRow(IDS.next(), ORG_X, PRODUCTION)))
        .isEqualTo(RLS_REFUSED);
    assertThat(insertAs("app_api", accountA, organizationRow(ORG_X))).isEqualTo(RLS_REFUSED);
  }

  // Organizações distintas

  @ParameterizedTest
  @ValueSource(strings = {"app_api", "app_worker", "app_seal"})
  void orgScopeSeesNoRowOfAnotherOrganization(String role) throws SQLException {
    assertThat(readAs(role, "org", PRODUCTION, ORG_X, null, ACCOUNTS)).doesNotContain("y-prod");
    assertThat(readAs(role, "org", PRODUCTION, ORG_X, null, ORGANIZATIONS)).doesNotContain("org-y");
    assertThat(readAs(role, "org", PRODUCTION, ORG_Y, null, ACCOUNTS)).containsExactly("y-prod");
  }

  @ParameterizedTest
  @ValueSource(strings = {"app_api", "app_worker", "app_seal"})
  void contextWithTheOrganizationOfXAndTheAccountOfYSeesNothing(String role) throws SQLException {
    // A função só valida a forma e aceita a combinação; a política não mostra nada.
    assertThat(readAs(role, "account", PRODUCTION, ORG_X, Y_PROD, ORGANIZATIONS)).isEmpty();
    assertThat(readAs(role, "account", PRODUCTION, ORG_X, Y_PROD, ACCOUNTS)).isEmpty();
    assertThat(readAs(role, "account", PRODUCTION, ORG_X, Y_PROD, BAIT)).isEmpty();
  }

  @Test
  void combinationSetDirectlyWithSetConfigSeesNothing() throws SQLException {
    try (Connection connection = database.connectAs("app_api")) {
      connection.setAutoCommit(false);
      markCurrentTransaction(connection);
      setLocal(connection, variables("account", PRODUCTION, ORG_X, Y_PROD));

      assertThat(strings(connection, ORGANIZATIONS)).isEmpty();
      assertThat(strings(connection, ACCOUNTS)).isEmpty();
      assertThat(strings(connection, BAIT)).isEmpty();

      connection.rollback();
    }
  }

  @Test
  void orgScopeCannotWriteRowsOfAnotherOrganization() throws SQLException {
    Context orgX = connection -> openContext(connection, "org", PRODUCTION, ORG_X, null);

    assertThat(insertAs("app_api", orgX, accountRow(IDS.next(), ORG_Y, PRODUCTION)))
        .isEqualTo(RLS_REFUSED);
    assertThat(insertAs("app_api", orgX, organizationRow(ORG_Y))).isEqualTo(RLS_REFUSED);
    assertThat(insertAs("app_api", orgX, organizationRow(IDS.next()))).isEqualTo(RLS_REFUSED);
  }

  // Ambientes

  @ParameterizedTest
  @ValueSource(strings = {"app_api", "app_worker", "app_seal"})
  void environmentsDoNotSeeEachOtherInBothScopes(String role) throws SQLException {
    assertThat(readAs(role, "org", PRODUCTION, ORG_X, null, ACCOUNTS)).doesNotContain("x-sandbox");
    assertThat(readAs(role, "org", SANDBOX, ORG_X, null, ACCOUNTS)).containsExactly("x-sandbox");
    assertThat(readAs(role, "account", PRODUCTION, ORG_X, X_SANDBOX, ACCOUNTS)).isEmpty();
    assertThat(readAs(role, "account", SANDBOX, ORG_X, X_PROD_A, ACCOUNTS)).isEmpty();
    assertThat(readAs(role, "account", SANDBOX, ORG_X, X_SANDBOX, ACCOUNTS))
        .containsExactly("x-sandbox");
  }

  @ParameterizedTest
  @ValueSource(strings = {"Production", "sandbox ", ""})
  void malformedEnvironmentSeesNothingAndIsRefusedByTheFunction(String environment)
      throws SQLException {
    for (String scope : List.of("org", "account")) {
      try (Connection connection = database.connectAs("app_api")) {
        connection.setAutoCommit(false);
        markCurrentTransaction(connection);
        setLocal(
            connection,
            variables(scope, environment, ORG_X, scope.equals("account") ? X_PROD_A : null));
        // set_config com valor vazio vira NULL pelo NULLIF da política.
        assertThat(strings(connection, ORGANIZATIONS)).as(scope).isEmpty();
        assertThat(strings(connection, ACCOUNTS)).as(scope).isEmpty();
        connection.rollback();
      }
    }
    try (Connection connection = database.connectAs("app_api")) {
      connection.setAutoCommit(false);
      assertThatThrownBy(() -> openContext(connection, "org", environment, ORG_X, null))
          .isInstanceOf(SQLException.class)
          .extracting(error -> ((SQLException) error).getSQLState())
          .isEqualTo("TC001");
      connection.rollback();
    }
  }

  // Colunas de account e organization

  @Test
  void accountDefaultsAreTheOtpBeforeContentActiveAndNoRequirements() throws SQLException {
    UUID id = IDS.next();
    try (Connection admin = database.admin()) {
      admin.setAutoCommit(false);
      TenantFixtures.createAccount(admin, id, ORG_X, PRODUCTION, "defaults", CLOCK.instant());
      assertThat(
              strings(
                  admin,
                  "SELECT otp_moment || ' ' || status || ' ' || requires_unique_external_reference"
                      + " || ' ' || requires_geolocation FROM public.account WHERE id = '"
                      + id
                      + "'"))
          .containsExactly("before_content active false false");
      admin.rollback();
    }
  }

  @Test
  void otpMomentAcceptsOnlyTheTwoValues() throws SQLException {
    assertThat(adminInsert(accountWith("otp_moment", "before_content"))).isEqualTo(INSERTED);
    assertThat(adminInsert(accountWith("otp_moment", "before_signing"))).isEqualTo(INSERTED);
    assertThat(adminInsert(accountWith("otp_moment", "after_signing"))).isEqualTo("23514");
    assertThat(adminInsert(accountWith("otp_moment", ""))).isEqualTo("23514");
    assertThat(adminInsert(accountWith("otp_moment", null))).isEqualTo("23502");
  }

  @Test
  void retentionsMustBePositiveAndInformed() throws SQLException {
    for (String column : List.of("document_retention_years", "image_retention_days")) {
      assertThat(adminInsert(accountWith(column, 1))).as(column).isEqualTo(INSERTED);
      assertThat(adminInsert(accountWith(column, 0))).as(column).isEqualTo("23514");
      assertThat(adminInsert(accountWith(column, -1))).as(column).isEqualTo("23514");
      assertThat(adminInsert(accountWith(column, null))).as(column).isEqualTo("23502");
      assertThat(adminInsert(accountWithout(column))).as(column).isEqualTo("23502");
    }
  }

  @Test
  void retentionColumnsHaveNoDefault() throws SQLException {
    try (Connection admin = database.admin()) {
      assertThat(
              strings(
                  admin,
                  "SELECT a.attname || ' ' || a.attnotnull || ' ' || a.atthasdef"
                      + " FROM pg_catalog.pg_attribute a"
                      + " WHERE a.attrelid = 'public.account'::regclass"
                      + " AND a.attname IN ('document_retention_years', 'image_retention_days')"
                      + " ORDER BY a.attname"))
          .containsExactly(
              "document_retention_years true false", "image_retention_days true false");
    }
  }

  @Test
  void accountEnvironmentAndStatusAcceptOnlyTheirValues() throws SQLException {
    assertThat(adminInsert(accountWith("status", "deactivated"))).isEqualTo(INSERTED);
    assertThat(adminInsert(accountWith("status", "suspended"))).isEqualTo("23514");
    assertThat(adminInsert(accountWith("environment", "staging"))).isEqualTo("23514");
    assertThat(adminInsert(accountWith("organization_id", IDS.next()))).isEqualTo("23503");
  }

  @Test
  void organizationStatusIsActiveOrDeactivatedAndStartsActive() throws SQLException {
    UUID id = IDS.next();
    try (Connection admin = database.admin()) {
      admin.setAutoCommit(false);
      TenantFixtures.createOrganization(admin, id, "defaults", CLOCK.instant());
      assertThat(strings(admin, "SELECT status FROM public.organization WHERE id = '" + id + "'"))
          .containsExactly("active");
      admin.rollback();
    }
    assertThat(adminInsert(organizationWithStatus("active"))).isEqualTo(INSERTED);
    assertThat(adminInsert(organizationWithStatus("deactivated"))).isEqualTo(INSERTED);
    assertThat(adminInsert(organizationWithStatus("suspended"))).isEqualTo("23514");
    assertThat(adminInsert(organizationWithStatus(null))).isEqualTo("23502");
  }

  // Chave estrangeira composta de job para account

  @Test
  void jobWithTheAccountOfAnotherOrganizationIsRefusedLikeAMissingAccount() throws SQLException {
    SQLException otherOrganization = jobInsertError("org", ORG_X, null, ORG_X, Y_PROD, PRODUCTION);
    SQLException missingAccount = jobInsertError("org", ORG_X, null, ORG_X, IDS.next(), PRODUCTION);

    assertThat(otherOrganization.getSQLState()).isEqualTo("23503");
    assertThat(missingAccount.getSQLState()).isEqualTo("23503");
    assertThat(withoutIds(otherOrganization.getMessage()))
        .isEqualTo(withoutIds(missingAccount.getMessage()));
  }

  @Test
  void jobWithAnIncoherentTenantIsRefusedEvenWhenThePolicyAcceptsIt() throws SQLException {
    // Contexto montado com a organização de X e a conta de Y: o WITH CHECK aceita a linha.
    assertThat(jobInsertError("account", ORG_X, Y_PROD, ORG_X, Y_PROD, PRODUCTION).getSQLState())
        .isEqualTo("23503");
    // Conta de X no ambiente errado.
    assertThat(jobInsertError("org", ORG_X, null, ORG_X, X_SANDBOX, PRODUCTION).getSQLState())
        .isEqualTo("23503");
  }

  @Test
  void jobWithItsOwnAccountIsAccepted() throws SQLException {
    try (Connection connection = database.connectAs("app_api")) {
      connection.setAutoCommit(false);
      openContext(connection, "account", PRODUCTION, ORG_X, X_PROD_A);
      assertThat(insertJob(connection, ORG_X, X_PROD_A, PRODUCTION)).isEqualTo(1);
      connection.rollback();
    }
  }

  // Apoio

  /** Abre o contexto na transação da conexão. */
  @FunctionalInterface
  private interface Context {
    void open(Connection connection) throws SQLException;
  }

  private record Row(String sql, List<@Nullable Object> parameters) {}

  private static Row organizationRow(UUID id) {
    return new Row(
        "INSERT INTO public.organization (id, name, created_at) VALUES (?, ?, ?)",
        List.of(id, "inserted", Timestamp.from(CLOCK.instant())));
  }

  private static Row organizationWithStatus(@Nullable String status) {
    List<@Nullable Object> parameters = new ArrayList<>();
    parameters.add(IDS.next());
    parameters.add("status");
    parameters.add(status);
    parameters.add(Timestamp.from(CLOCK.instant()));
    return new Row(
        "INSERT INTO public.organization (id, name, status, created_at) VALUES (?, ?, ?, ?)",
        parameters);
  }

  private static Row accountRow(UUID id, UUID organizationId, String environment) {
    Map<String, @Nullable Object> columns = accountColumns();
    columns.put("id", id);
    columns.put("organization_id", organizationId);
    columns.put("environment", environment);
    return insertInto("public.account", columns);
  }

  private static Row accountWith(String column, @Nullable Object value) {
    Map<String, @Nullable Object> columns = accountColumns();
    columns.put(column, value);
    return insertInto("public.account", columns);
  }

  private static Row accountWithout(String column) {
    Map<String, @Nullable Object> columns = accountColumns();
    columns.remove(column);
    return insertInto("public.account", columns);
  }

  private static Map<String, @Nullable Object> accountColumns() {
    Map<String, @Nullable Object> columns = new LinkedHashMap<>();
    columns.put("id", IDS.next());
    columns.put("organization_id", ORG_X);
    columns.put("environment", PRODUCTION);
    columns.put("name", "inserted");
    columns.put("document_retention_years", TenantFixtures.DOCUMENT_RETENTION_YEARS);
    columns.put("image_retention_days", TenantFixtures.IMAGE_RETENTION_DAYS);
    columns.put("created_at", Timestamp.from(CLOCK.instant()));
    return columns;
  }

  private static Row insertInto(String table, Map<String, @Nullable Object> columns) {
    String names = String.join(", ", columns.keySet());
    String marks = String.join(", ", columns.keySet().stream().map(name -> "?").toList());
    return new Row(
        "INSERT INTO " + table + " (" + names + ") VALUES (" + marks + ")",
        new ArrayList<>(columns.values()));
  }

  private static int execute(Connection connection, Row row) throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement(row.sql())) {
      for (int index = 0; index < row.parameters().size(); index++) {
        Object value = row.parameters().get(index);
        if (value == null) {
          statement.setNull(index + 1, Types.NULL);
        } else {
          statement.setObject(index + 1, value);
        }
      }
      return statement.executeUpdate();
    }
  }

  /** Grava a linha como administrador numa transação desfeita e devolve o desfecho. */
  private static String adminInsert(Row row) throws SQLException {
    try (Connection admin = database.admin()) {
      admin.setAutoCommit(false);
      try {
        execute(admin, row);
        return INSERTED;
      } catch (SQLException error) {
        return error.getSQLState();
      } finally {
        admin.rollback();
      }
    }
  }

  /**
   * Grava a linha como o papel, com {@code INSERT} concedido só nesta transação, depois de abrir o
   * contexto. Devolve {@code 42501 rls} quando a política recusa, o SQLSTATE de outra recusa ou
   * {@code inserted}.
   */
  private static String insertAs(String role, Context context, Row row) throws SQLException {
    try (Connection admin = database.admin()) {
      admin.setAutoCommit(false);
      try (Statement statement = admin.createStatement()) {
        statement.execute("GRANT INSERT ON public.organization, public.account TO " + role);
        statement.execute("SET LOCAL ROLE " + role);
      }
      context.open(admin);
      try {
        execute(admin, row);
        return INSERTED;
      } catch (SQLException error) {
        String message = String.valueOf(error.getMessage());
        return error.getSQLState() + (message.contains("row-level security") ? " rls" : "");
      } finally {
        admin.rollback();
      }
    }
  }

  private static SQLException jobInsertError(
      String scope,
      UUID contextOrganization,
      @Nullable UUID contextAccount,
      UUID organizationId,
      UUID accountId,
      String environment)
      throws SQLException {
    try (Connection connection = database.connectAs("app_api")) {
      connection.setAutoCommit(false);
      openContext(connection, scope, environment, contextOrganization, contextAccount);
      try {
        insertJob(connection, organizationId, accountId, environment);
      } catch (SQLException error) {
        return error;
      } finally {
        connection.rollback();
      }
    }
    throw new AssertionError("o job foi gravado");
  }

  private static int insertJob(
      Connection connection, UUID organizationId, UUID accountId, String environment)
      throws SQLException {
    try (PreparedStatement statement =
        connection.prepareStatement(
            "INSERT INTO public.job (id, organization_id, account_id, environment, type,"
                + " max_attempts, run_at, created_at) VALUES (?, ?, ?, ?, 'test.tenancy', 1, ?, ?)")) {
      statement.setObject(1, IDS.next());
      statement.setObject(2, organizationId);
      statement.setObject(3, accountId);
      statement.setString(4, environment);
      statement.setTimestamp(5, Timestamp.from(CLOCK.instant()));
      statement.setTimestamp(6, Timestamp.from(CLOCK.instant()));
      return statement.executeUpdate();
    }
  }

  private static String withoutIds(@Nullable String message) {
    return String.valueOf(message)
        .replaceAll("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}", "<id>");
  }

  private static List<String> readAs(
      String role,
      String scope,
      String environment,
      UUID organizationId,
      @Nullable UUID accountId,
      String query)
      throws SQLException {
    try (Connection connection = database.connectAs(role)) {
      connection.setAutoCommit(false);
      openContext(connection, scope, environment, organizationId, accountId);
      List<String> values = strings(connection, query);
      connection.rollback();
      return values;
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

  /** Variáveis de contexto; as nulas ficam de fora. */
  private static Map<String, String> variables(
      @Nullable String scope,
      @Nullable String environment,
      @Nullable UUID organizationId,
      @Nullable UUID accountId) {
    Map<String, String> variables = new LinkedHashMap<>();
    if (scope != null) {
      variables.put("app.scope", scope);
    }
    if (environment != null) {
      variables.put("app.env", environment);
    }
    if (organizationId != null) {
      variables.put("app.org_id", organizationId.toString());
    }
    if (accountId != null) {
      variables.put("app.account_id", accountId.toString());
    }
    return variables;
  }

  /** Grava em app.xact_id o id da transação corrente, como faz open_tenant_context. */
  private static void markCurrentTransaction(Connection connection) throws SQLException {
    setLocal(
        connection,
        Map.of("app.xact_id", strings(connection, "SELECT pg_current_xact_id()::text").getFirst()));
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

  private static void insertBait(
      Connection admin, UUID organizationId, UUID accountId, String environment, String label)
      throws SQLException {
    try (PreparedStatement statement =
        admin.prepareStatement(
            "INSERT INTO rls_test.tenant_bait"
                + " (id, organization_id, account_id, environment, label)"
                + " VALUES (?, ?, ?, ?, ?)")) {
      statement.setObject(1, IDS.next());
      statement.setObject(2, organizationId);
      statement.setObject(3, accountId);
      statement.setString(4, environment);
      statement.setString(5, label);
      statement.executeUpdate();
    }
  }

  private static List<String> strings(Connection connection, String sql) throws SQLException {
    List<String> values = new ArrayList<>();
    try (Statement statement = connection.createStatement();
        ResultSet result = statement.executeQuery(sql)) {
      while (result.next()) {
        values.add(result.getString(1));
      }
    }
    return values;
  }

  private static String resource(String path) throws IOException {
    try (InputStream in = TenancySchemaIT.class.getResourceAsStream(path)) {
      if (in == null) {
        throw new IOException("Recurso de teste ausente: " + path);
      }
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
  }
}
