package io.github.okeimind.db;

import static io.github.okeimind.db.EnvelopeFixtures.PRODUCTION;
import static io.github.okeimind.db.EnvelopeFixtures.SANDBOX;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.db.EnvelopeFixtures.Ids;
import io.github.okeimind.db.EnvelopeFixtures.Tenant;
import io.github.okeimind.shared.UuidV7Generator;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.postgresql.util.PSQLException;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Produção e sandbox no banco, dirigido pelo catálogo: toda tabela com a coluna {@code environment}
 * está numa lista fixa no teste, tem a condição de ambiente na política e a chave composta para
 * {@code account}, e a que guarda a rota de storage tem a chave composta para {@code
 * storage_location (id, environment)}. Pelos papéis reais {@code app_api} e {@code app_worker}, com
 * SQL direto, as linhas de um ambiente ficam invisíveis no outro, com a mesma organização no escopo
 * {@code org} e com a conta do outro ambiente no escopo {@code account}; o {@code INSERT} com o
 * ambiente diferente do contexto é recusado pelo {@code WITH CHECK}; o trio da chave composta
 * recusa a conta de um ambiente com o {@code environment} do outro; e o contexto montado à mão com
 * {@code set_config} na mesma transação não mostra a organização de outro tenant.
 *
 * <p>A escrita roda como o papel por {@code SET ROLE}, numa transação desfeita do administrador que
 * concede o {@code INSERT} e desliga os gatilhos de usuário: assim só a política decide, também nas
 * tabelas em que o papel não tem o grant.
 */
@Testcontainers
class EnvironmentCatalogIT {

  /**
   * Tabelas de tenant com a coluna {@code environment}. Lista fixa, nunca derivada da migração:
   * quem cria tabela de tenant acrescenta a linha aqui.
   */
  static final List<String> ENVIRONMENT_TENANT_TABLES =
      List.of(
          "public.account",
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

  /** Tabelas com {@code environment} que não são de tenant, cada uma com o motivo. */
  static final Map<String, String> ENVIRONMENT_TABLES_WITHOUT_TENANT =
      Map.of(
          "public.storage_location",
          "rotas de storage por ambiente e classe de dado, sem organização nem conta",
          "public.audit_checkpoint",
          "checkpoints da âncora, um por ambiente, sem dado de tenant",
          "public.audit_checkpoint_leaf",
          "folhas dos checkpoints da âncora, com o escopo opaco, sem dado de tenant",
          "public.audit_anchor_halt",
          "parada persistente da âncora por ambiente, com motivo, id do checkpoint e instante",
          "public.audit_anchor_halt_ack",
          "reconhecimento da parada da âncora, com o id do operador e o instante",
          "public.control_run",
          "última conclusão dos controles periódicos, com o controle, o instante e a contagem");

  /** Condição de ambiente da política, como o {@code pg_get_expr} a escreve. */
  private static final Pattern ENVIRONMENT_CONDITION =
      Pattern.compile(
          "\\(environment = NULLIF\\(current_setting\\('app\\.env'::text, true\\), ''::text\\)\\)");

  private static final List<String> ROLES = List.of("app_api", "app_worker");

  private static final Clock CLOCK =
      Clock.fixed(Instant.parse("2026-12-12T10:00:00.500Z"), ZoneOffset.UTC);
  private static final UuidV7Generator IDS = new UuidV7Generator(CLOCK);

  private static final UUID ORG_X = IDS.next();
  private static final UUID ORG_Y = IDS.next();
  private static final Tenant X_PRODUCTION = new Tenant(ORG_X, IDS.next(), PRODUCTION);
  private static final Tenant X_SANDBOX = new Tenant(ORG_X, IDS.next(), SANDBOX);
  private static final Tenant Y_PRODUCTION = new Tenant(ORG_Y, IDS.next(), PRODUCTION);
  private static final Tenant Y_SANDBOX = new Tenant(ORG_Y, IDS.next(), SANDBOX);
  private static final List<Tenant> TENANTS =
      List.of(X_PRODUCTION, X_SANDBOX, Y_PRODUCTION, Y_SANDBOX);

  @Container private static final PostgreSQLContainer POSTGRES = MigratedPostgres.newContainer();

  private static MigratedPostgres database;
  private static final Map<Tenant, Ids> ENVELOPES = new LinkedHashMap<>();
  private static final Map<String, UUID> LOCATIONS = new LinkedHashMap<>();

  @BeforeAll
  static void createRowsInBothEnvironments() throws SQLException {
    database = MigratedPostgres.migrate(POSTGRES);
    Instant now = CLOCK.instant();
    try (Connection admin = database.admin()) {
      TenantFixtures.createOrganization(admin, ORG_X, "org-x", now);
      TenantFixtures.createOrganization(admin, ORG_Y, "org-y", now);
      for (Tenant tenant : TENANTS) {
        TenantFixtures.createAccount(
            admin,
            tenant.accountId(),
            tenant.organizationId(),
            tenant.environment(),
            "account",
            now);
      }
      for (String environment : List.of(PRODUCTION, SANDBOX)) {
        LOCATIONS.put(environment, EnvelopeFixtures.storageLocation(admin, environment));
      }
      for (Tenant tenant : TENANTS) {
        CredentialFixtures.create(
            admin,
            CredentialFixtures.Spec.of(
                tenant.organizationId(), tenant.accountId(), tenant.environment(), now));
        CredentialFixtures.create(
            admin,
            CredentialFixtures.Spec.of(tenant.organizationId(), null, tenant.environment(), now));
        insertJob(admin, tenant, IDS.next());
        insertAuditRows(admin, tenant);
        EnvelopeFixtures.insert(
            admin, "idempotency_record", idempotencyRow(tenant, CLOCK.instant()));
        admin.setAutoCommit(false);
        ENVELOPES.put(
            tenant,
            EnvelopeFixtures.insertAll(
                admin, IDS, LOCATIONS.get(tenant.environment()), tenant, now));
        EnvelopeFixtures.insert(
            admin, "notification", rowFor(admin, "public.notification", tenant, tenant));
        // A linha de outbox fica num envelope próprio, com a trilha dele gravada antes: o banco
        // não aceita outbox sem o evento de trilha, e a cabeça do envelope das iscas fica livre.
        UUID outboxEnvelope = EnvelopeFixtures.envelopeRow(admin, tenant, now);
        EnvelopeFixtures.envelopeTrail(admin, tenant, outboxEnvelope, "envelope.created");
        Map<String, @Nullable Object> outbox = rowFor(admin, "public.outbox_event", tenant, tenant);
        outbox.put("envelope_id", outboxEnvelope);
        outbox.put("sequence", 1L);
        outbox.put("payload", outboxPayload(outbox));
        EnvelopeFixtures.insert(admin, "outbox_event", outbox);
        admin.commit();
        admin.setAutoCommit(true);
      }
    }
  }

  // Catálogo

  @Test
  void everyTableWithEnvironmentIsListedAndHasThePolicyConditionAndTheCompositeKey()
      throws SQLException {
    try (Connection admin = database.admin()) {
      assertThat(catalogViolations(admin)).isEmpty();
      assertThat(tablesWithEnvironment(admin))
          .containsExactlyInAnyOrderElementsOf(
              Stream.concat(
                      ENVIRONMENT_TENANT_TABLES.stream(),
                      ENVIRONMENT_TABLES_WITHOUT_TENANT.keySet().stream())
                  .toList());
    }
  }

  /**
   * Iscas numa transação desfeita: tabela de tenant nova sem política nem chave, política de uma
   * tabela listada sem a condição de ambiente e chave composta removida.
   */
  @Test
  void newTenantTablePolicyWithoutEnvironmentAndMissingKeyAreCaught() throws SQLException {
    try (Connection admin = database.admin()) {
      admin.setAutoCommit(false);
      try (Statement statement = admin.createStatement()) {
        statement.execute(
            "CREATE TABLE public.bait_environment (id uuid PRIMARY KEY, organization_id uuid,"
                + " account_id uuid, environment text)");
        statement.execute("DROP POLICY tenant_isolation ON public.envelope");
        statement.execute(
            "CREATE POLICY tenant_isolation ON public.envelope USING ("
                + "NULLIF(current_setting('app.xact_id', true), '') ="
                + " pg_current_xact_id_if_assigned()::text"
                + " AND organization_id = NULLIF(current_setting('app.org_id', true), '')::uuid"
                + " AND CASE NULLIF(current_setting('app.scope', true), '')"
                + " WHEN 'org' THEN true"
                + " WHEN 'account' THEN account_id ="
                + " NULLIF(current_setting('app.account_id', true), '')::uuid"
                + " ELSE false END)");
        String fileKey = compositeKeyOf(admin, "public.file");
        statement.execute("ALTER TABLE public.file DROP CONSTRAINT " + fileKey);
        String routeKey = storageRouteKeyOf(admin, "public.file");
        statement.execute("ALTER TABLE public.file DROP CONSTRAINT " + routeKey);

        assertThat(catalogViolations(admin))
            .contains(
                "public.bait_environment is not in the list",
                "public.bait_environment without forced row security",
                "public.bait_environment without the environment condition",
                "public.bait_environment without the composite key to account",
                "public.envelope without the environment condition",
                "public.file without the composite key to account",
                "public.file without the composite key to storage_location");
      } finally {
        admin.rollback();
      }
    }
  }

  // Leitura pelos papéis reais

  static Stream<Arguments> rolesAndTables() {
    List<Arguments> cases = new ArrayList<>();
    for (String role : ROLES) {
      for (String table : ENVIRONMENT_TENANT_TABLES) {
        cases.add(Arguments.of(role, table));
      }
    }
    return cases.stream();
  }

  /**
   * No escopo {@code org} de X em cada ambiente, o papel vê só as linhas de X naquele ambiente; no
   * escopo {@code account} com a conta de X do outro ambiente, não vê nada.
   */
  @ParameterizedTest(name = "{0} {1}")
  @MethodSource("rolesAndTables")
  void rowsOfOneEnvironmentAreInvisibleInTheOther(String role, String table) throws SQLException {
    Map<String, String> seen = new LinkedHashMap<>();
    seen.put("org x production", visible(role, table, "org", PRODUCTION, ORG_X, null));
    seen.put("org x sandbox", visible(role, table, "org", SANDBOX, ORG_X, null));
    seen.put(
        "sandbox account in production",
        visible(role, table, "account", PRODUCTION, ORG_X, X_SANDBOX.accountId()));
    seen.put(
        "production account in sandbox",
        visible(role, table, "account", SANDBOX, ORG_X, X_PRODUCTION.accountId()));
    seen.put(
        "own production account",
        visible(role, table, "account", PRODUCTION, ORG_X, X_PRODUCTION.accountId()));

    if (!readable(role, table)) {
      assertThat(seen.values()).as(table).containsOnly("42501");
      return;
    }
    assertThat(seen.get("org x production")).isEqualTo(expected(table, X_PRODUCTION, true));
    assertThat(seen.get("org x sandbox")).isEqualTo(expected(table, X_SANDBOX, true));
    assertThat(seen.get("sandbox account in production")).isEqualTo("");
    assertThat(seen.get("production account in sandbox")).isEqualTo("");
    assertThat(seen.get("own production account")).isEqualTo(expected(table, X_PRODUCTION, false));
  }

  /**
   * Contexto montado à mão com {@code set_config} na mesma transação: com a organização Y e o
   * ambiente de cada lado, nenhuma linha de X aparece; trocar só o ambiente no meio da transação
   * mostra só as linhas do ambiente novo, sem misturar os dois.
   */
  @ParameterizedTest(name = "{0} {1}")
  @MethodSource("rolesAndTables")
  void handMountedContextShowsNoOtherOrganizationAndNeverMixesEnvironments(
      String role, String table) throws SQLException {
    try (Connection connection = database.connectAs(role)) {
      connection.setAutoCommit(false);
      try {
        for (String environment : List.of(PRODUCTION, SANDBOX)) {
          setConfig(connection, "app.scope", "org");
          setConfig(connection, "app.env", environment);
          setConfig(connection, "app.org_id", ORG_Y.toString());
          setConfig(connection, "app.account_id", "");
          try (Statement statement = connection.createStatement()) {
            statement.execute("SELECT set_config('app.xact_id', pg_current_xact_id()::text, true)");
          }
          String seen = rows(connection, table);
          if (seen.equals("42501")) {
            assertThat(readable(role, table)).isFalse();
            return;
          }
          assertThat(seen)
              .as(environment)
              .isEqualTo(expected(table, tenantOf(ORG_Y, environment), true));
        }
        connection.rollback();

        EnvelopeFixtures.openContext(connection, "org", PRODUCTION, ORG_X, null);
        String before = rows(connection, table);
        setConfig(connection, "app.env", SANDBOX);
        String after = rows(connection, table);
        assertThat(before).isEqualTo(expected(table, X_PRODUCTION, true));
        assertThat(after).isEqualTo(expected(table, X_SANDBOX, true));
      } finally {
        connection.rollback();
      }
    }
  }

  // Escrita

  /** O {@code INSERT} com o ambiente diferente do contexto é recusado pelo {@code WITH CHECK}. */
  @ParameterizedTest(name = "{0} {1}")
  @MethodSource("rolesAndTables")
  void insertWithTheOtherEnvironmentIsRefusedByTheWithCheck(String role, String table)
      throws SQLException {
    assertThat(insertAs(role, table, X_PRODUCTION, X_SANDBOX)).isEqualTo("42501 rls");
    assertThat(insertAs(role, table, X_SANDBOX, X_PRODUCTION)).isEqualTo("42501 rls");
    assertThat(insertAs(role, table, X_PRODUCTION, X_PRODUCTION)).as("controle").isEqualTo("ok");
    assertThat(insertAs(role, table, X_SANDBOX, X_SANDBOX)).as("controle").isEqualTo("ok");
  }

  /**
   * A linha de {@code file} de um ambiente não aponta para a rota de storage do outro: o {@code
   * app_api}, no escopo da própria conta e com o grant de inserção dele, e o administrador, que
   * ignora a RLS, recebem {@code 23503}. Com a rota do próprio ambiente, a gravação passa.
   */
  @Test
  void fileCannotPointToTheStorageRouteOfTheOtherEnvironment() throws SQLException {
    for (Tenant tenant : List.of(X_SANDBOX, X_PRODUCTION)) {
      String other = tenant.environment().equals(PRODUCTION) ? SANDBOX : PRODUCTION;
      UUID otherRoute = LOCATIONS.get(other);
      UUID ownRoute = LOCATIONS.get(tenant.environment());

      assertThat(insertFile("app_api", tenant, otherRoute))
          .as(tenant.environment())
          .startsWith("23503");
      assertThat(insertFile(null, tenant, otherRoute)).as(tenant.environment()).startsWith("23503");
      assertThat(insertFile("app_api", tenant, ownRoute)).as("controle").isEqualTo("ok");
      assertThat(insertFile(null, tenant, ownRoute)).as("controle").isEqualTo("ok");
    }
  }

  /**
   * {@code INSERT} de um arquivo novo do tenant com a rota dada, numa transação desfeita: pelo
   * papel de runtime, com a conexão dele e o contexto da conta, ou pelo administrador quando o
   * papel é nulo.
   */
  private static String insertFile(@Nullable String role, Tenant tenant, UUID route)
      throws SQLException {
    try (Connection connection = role == null ? database.admin() : database.connectAs(role)) {
      connection.setAutoCommit(false);
      try {
        if (role != null) {
          EnvelopeFixtures.openAccount(connection, tenant);
        }
        Ids ids = EnvelopeFixtures.newIds(IDS, route);
        Map<String, @Nullable Object> row =
            EnvelopeFixtures.defaults("file", ids, tenant, CLOCK.instant());
        row.put("storage_key", tenant.environment() + "/" + tenant.accountId() + "/" + ids.file());
        return insertState(connection, "public.file", row);
      } finally {
        connection.rollback();
      }
    }
  }

  /**
   * O trio da chave composta recusa a conta de um ambiente gravada com o {@code environment} do
   * outro, mesmo pelo administrador, que ignora a RLS.
   */
  @ParameterizedTest(name = "{0}")
  @MethodSource("tablesWithAccount")
  void compositeKeyRefusesTheAccountOfOneEnvironmentWithTheOther(String table) throws SQLException {
    Tenant productionAccountAsSandbox = new Tenant(ORG_X, X_PRODUCTION.accountId(), SANDBOX);
    Tenant sandboxAccountAsProduction = new Tenant(ORG_X, X_SANDBOX.accountId(), PRODUCTION);

    for (Tenant forged : List.of(productionAccountAsSandbox, sandboxAccountAsProduction)) {
      try (Connection admin = database.admin()) {
        admin.setAutoCommit(false);
        try (Statement statement = admin.createStatement()) {
          statement.execute("ALTER TABLE " + table + " DISABLE TRIGGER USER");
          Tenant parents = forged.environment().equals(PRODUCTION) ? X_SANDBOX : X_PRODUCTION;
          assertThat(insertState(admin, table, rowFor(admin, table, forged, parents)))
              .as(forged.environment())
              .startsWith("23503");
        } finally {
          admin.rollback();
        }
      }
    }
  }

  static Stream<String> tablesWithAccount() {
    return ENVIRONMENT_TENANT_TABLES.stream().filter(table -> !table.equals("public.account"));
  }

  // Apoio do catálogo

  /** Problemas do catálogo, um texto por problema. */
  static List<String> catalogViolations(Connection admin) throws SQLException {
    List<String> violations = new ArrayList<>();
    Set<String> listed = new TreeSet<>(ENVIRONMENT_TENANT_TABLES);
    for (String table : tablesWithEnvironment(admin)) {
      if (ENVIRONMENT_TABLES_WITHOUT_TENANT.containsKey(table)) {
        continue;
      }
      if (!listed.contains(table)) {
        violations.add(table + " is not in the list");
      }
      if (!forcedRowSecurity(admin, table)) {
        violations.add(table + " without forced row security");
      }
      List<String> expressions = policyExpressions(admin, table);
      if (expressions.isEmpty()
          || !expressions.stream().allMatch(e -> ENVIRONMENT_CONDITION.matcher(e).find())) {
        violations.add(table + " without the environment condition");
      }
      if (!table.equals("public.account") && compositeKeyOf(admin, table) == null) {
        violations.add(table + " without the composite key to account");
      }
      if (hasColumn(admin, table, "storage_location_id")
          && storageRouteKeyOf(admin, table) == null) {
        violations.add(table + " without the composite key to storage_location");
      }
    }
    for (String table : listed) {
      if (!tablesWithEnvironment(admin).contains(table)) {
        violations.add(table + " is listed but has no environment column");
      }
    }
    return violations;
  }

  static List<String> tablesWithEnvironment(Connection admin) throws SQLException {
    return EnvelopeFixtures.strings(
        admin,
        "SELECT n.nspname || '.' || c.relname FROM pg_catalog.pg_class c"
            + " JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace"
            + " JOIN pg_catalog.pg_attribute a ON a.attrelid = c.oid"
            + " WHERE c.relkind IN ('r', 'p') AND a.attname = 'environment' AND a.attnum > 0"
            + " AND NOT a.attisdropped"
            + " AND n.nspname NOT IN ('pg_catalog', 'information_schema')"
            + " AND n.nspname NOT LIKE 'pg\\_toast%' ORDER BY 1");
  }

  private static boolean forcedRowSecurity(Connection admin, String table) throws SQLException {
    return EnvelopeFixtures.strings(
            admin,
            "SELECT (relrowsecurity AND relforcerowsecurity)::text FROM pg_catalog.pg_class"
                + " WHERE oid = ?::regclass",
            table)
        .equals(List.of("true"));
  }

  /** {@code USING} e {@code WITH CHECK} de cada política da tabela; nulo vira texto vazio. */
  private static List<String> policyExpressions(Connection admin, String table)
      throws SQLException {
    return EnvelopeFixtures.strings(
        admin,
        "SELECT coalesce(pg_get_expr(polqual, polrelid), '') FROM pg_catalog.pg_policy"
            + " WHERE polrelid = ?::regclass"
            + " UNION ALL SELECT coalesce(pg_get_expr(polwithcheck, polrelid), '')"
            + " FROM pg_catalog.pg_policy WHERE polrelid = ?::regclass",
        table,
        table);
  }

  /**
   * Nome da chave estrangeira de {@code (account_id, organization_id, environment)} para {@code
   * account (id, organization_id, environment)}, coluna por coluna, ou nulo.
   */
  static @Nullable String compositeKeyOf(Connection admin, String table) throws SQLException {
    List<String> names =
        EnvelopeFixtures.strings(
            admin,
            "SELECT con.conname FROM pg_catalog.pg_constraint con"
                + " WHERE con.contype = 'f' AND con.conrelid = ?::regclass"
                + " AND con.confrelid = 'public.account'::regclass AND con.convalidated"
                + " AND (SELECT array_agg(a.attname::text || '>' || r.attname::text ORDER BY a.attname)"
                + "  FROM unnest(con.conkey, con.confkey) AS k(local, remote)"
                + "  JOIN pg_catalog.pg_attribute a"
                + "    ON a.attrelid = con.conrelid AND a.attnum = k.local"
                + "  JOIN pg_catalog.pg_attribute r"
                + "    ON r.attrelid = con.confrelid AND r.attnum = k.remote)"
                + " = ARRAY['account_id>id', 'environment>environment',"
                + " 'organization_id>organization_id']::text[]",
            table);
    return names.isEmpty() ? null : names.getFirst();
  }

  private static boolean hasColumn(Connection admin, String table, String column)
      throws SQLException {
    return !EnvelopeFixtures.strings(
            admin,
            "SELECT attname FROM pg_catalog.pg_attribute WHERE attrelid = ?::regclass"
                + " AND attname = ? AND attnum > 0 AND NOT attisdropped",
            table,
            column)
        .isEmpty();
  }

  /**
   * Nome da chave estrangeira de {@code (storage_location_id, environment)} para {@code
   * storage_location (id, environment)}, coluna por coluna, ou nulo.
   */
  static @Nullable String storageRouteKeyOf(Connection admin, String table) throws SQLException {
    List<String> names =
        EnvelopeFixtures.strings(
            admin,
            "SELECT con.conname FROM pg_catalog.pg_constraint con"
                + " WHERE con.contype = 'f' AND con.conrelid = ?::regclass"
                + " AND con.confrelid = 'public.storage_location'::regclass AND con.convalidated"
                + " AND (SELECT array_agg(a.attname::text || '>' || r.attname::text"
                + "  ORDER BY a.attname)"
                + "  FROM unnest(con.conkey, con.confkey) AS k(local, remote)"
                + "  JOIN pg_catalog.pg_attribute a"
                + "    ON a.attrelid = con.conrelid AND a.attnum = k.local"
                + "  JOIN pg_catalog.pg_attribute r"
                + "    ON r.attrelid = con.confrelid AND r.attnum = k.remote)"
                + " = ARRAY['environment>environment', 'storage_location_id>id']::text[]",
            table);
    return names.isEmpty() ? null : names.getFirst();
  }

  // Apoio da leitura

  /** O app_worker não lê signing_session, api_credential nem notification; o app_api não lê job. */
  private static boolean readable(String role, String table) {
    return switch (role) {
      case "app_worker" ->
          !table.equals("public.signing_session")
              && !table.equals("public.api_credential")
              && !table.equals("public.notification");
      case "app_api" -> !table.equals("public.job");
      default -> true;
    };
  }

  /**
   * Linhas visíveis no contexto, como texto {@code organização:conta:ambiente}, ordenado, ou o
   * SQLSTATE da leitura.
   */
  private static String visible(
      String role,
      String table,
      String scope,
      String environment,
      UUID organization,
      @Nullable UUID account)
      throws SQLException {
    try (Connection connection = database.connectAs(role)) {
      connection.setAutoCommit(false);
      try {
        EnvelopeFixtures.openContext(connection, scope, environment, organization, account);
        return rows(connection, table);
      } finally {
        connection.rollback();
      }
    }
  }

  private static String rows(Connection connection, String table) throws SQLException {
    String account = table.equals("public.account") ? "id" : "account_id";
    var savepoint = connection.setSavepoint();
    try {
      List<String> found =
          EnvelopeFixtures.strings(
              connection,
              "SELECT organization_id || ':' || coalesce("
                  + account
                  + "::text, '-') || ':' || environment FROM "
                  + table);
      return String.join(",", found.stream().sorted().toList());
    } catch (SQLException e) {
      connection.rollback(savepoint);
      return e.getSQLState();
    }
  }

  /** Texto esperado: as linhas do tenant, e as da organização no escopo org da credencial. */
  private static String expected(String table, Tenant tenant, boolean wholeOrganization) {
    List<String> rows = new ArrayList<>();
    String own = tenant.organizationId() + ":" + tenant.accountId() + ":" + tenant.environment();
    switch (table) {
      case "public.api_credential" -> {
        rows.add(own);
        if (wholeOrganization) {
          rows.add(tenant.organizationId() + ":-:" + tenant.environment());
        }
      }
      case "public.audit_chain", "public.audit_event", "public.envelope" -> {
        // Além do envelope e da trilha da conta, o envelope do outbox tem a trilha dele.
        rows.add(own);
        rows.add(own);
      }
      default -> rows.add(own);
    }
    return String.join(",", rows.stream().sorted().toList());
  }

  private static Tenant tenantOf(UUID organization, String environment) {
    return TENANTS.stream()
        .filter(t -> t.organizationId().equals(organization))
        .filter(t -> t.environment().equals(environment))
        .findFirst()
        .orElseThrow();
  }

  private static void setConfig(Connection connection, String name, String value)
      throws SQLException {
    try (PreparedStatement statement =
        connection.prepareStatement("SELECT set_config(?, ?, true)")) {
      statement.setString(1, name);
      statement.setString(2, value);
      statement.execute();
    }
  }

  // Apoio da escrita

  /**
   * Como o papel, por {@code SET ROLE} numa transação desfeita do administrador, no escopo {@code
   * org} de X no ambiente de {@code context}: {@code INSERT} de uma linha nova com o trio de {@code
   * row}, apontando para as mães do mesmo trio.
   */
  private static String insertAs(String role, String table, Tenant context, Tenant row)
      throws SQLException {
    try (Connection admin = database.admin()) {
      admin.setAutoCommit(false);
      try (Statement statement = admin.createStatement()) {
        Map<String, @Nullable Object> values = rowFor(admin, table, row, row);
        statement.execute("GRANT SELECT, INSERT ON " + table + " TO " + role);
        statement.execute("ALTER TABLE " + table + " DISABLE TRIGGER USER");
        statement.execute("SET LOCAL ROLE " + role);
        EnvelopeFixtures.openContext(admin, "org", context.environment(), ORG_X, null);
        String state = insertState(admin, table, values);
        return state.startsWith("42501") ? "42501 rls" : state;
      } finally {
        admin.rollback();
      }
    }
  }

  /**
   * Linha nova da tabela com o trio de {@code tenant} e as mães do envelope de {@code parents}.
   * Para {@code document}, grava antes um arquivo novo de {@code parents}, porque um arquivo vira
   * um documento só.
   */
  private static Map<String, @Nullable Object> rowFor(
      Connection admin, String table, Tenant tenant, Tenant parents) throws SQLException {
    Instant now = CLOCK.instant();
    String name = table.substring("public.".length());
    return switch (name) {
      case "account" -> {
        Map<String, @Nullable Object> row = new LinkedHashMap<>();
        row.put("id", IDS.next());
        row.put("organization_id", tenant.organizationId());
        row.put("environment", tenant.environment());
        row.put("name", "account");
        row.put("document_retention_years", TenantFixtures.DOCUMENT_RETENTION_YEARS);
        row.put("image_retention_days", TenantFixtures.IMAGE_RETENTION_DAYS);
        row.put("created_at", now);
        yield row;
      }
      case "api_credential" -> {
        Map<String, @Nullable Object> row = new LinkedHashMap<>();
        row.put("id", IDS.next());
        row.put("organization_id", tenant.organizationId());
        row.put("account_id", tenant.accountId());
        row.put("environment", tenant.environment());
        row.put("name", "credential");
        row.put("key_id", HexFormat.of().formatHex(EnvelopeFixtures.randomBytes(16)));
        row.put("secret_sha256", EnvelopeFixtures.randomBytes(32));
        row.put("scopes", new PgTextArray(List.of("envelopes:read")));
        row.put("created_at", now);
        yield row;
      }
      case "audit_chain" -> {
        Map<String, @Nullable Object> row = auditRow(tenant);
        row.put("scope_type", "envelope");
        row.put("scope_id", ENVELOPES.get(parents).envelope());
        row.put("last_seq", 0L);
        yield row;
      }
      case "audit_event" -> {
        Map<String, @Nullable Object> row = auditRow(tenant);
        row.put("scope_type", "account");
        row.put("scope_id", tenant.accountId());
        row.put("seq", 1_000L + Math.floorMod(IDS.next().getLeastSignificantBits(), 1_000_000L));
        row.put("prev_hash", EnvelopeFixtures.hex(EnvelopeFixtures.randomBytes(32)));
        row.put("hash", EnvelopeFixtures.hex(EnvelopeFixtures.randomBytes(32)));
        row.put("event_type", "test.environment");
        row.put("occurred_at", now);
        row.put("actor_type", "platform");
        row.put("actor_id", "test");
        row.put("payload", jsonb("{}"));
        yield row;
      }
      case "idempotency_record" -> idempotencyRow(tenant, now);
      case "notification" -> {
        Map<String, @Nullable Object> row = new LinkedHashMap<>();
        row.put("id", IDS.next());
        row.put("organization_id", tenant.organizationId());
        row.put("account_id", tenant.accountId());
        row.put("environment", tenant.environment());
        row.put("signer_id", ENVELOPES.get(parents).signer());
        row.put("channel", "email");
        row.put("type", "otp");
        row.put("masked_destination", "a***@***.com");
        row.put("status", "sent");
        row.put("provider", "local_sink");
        row.put("provider_message_id", IDS.next().toString());
        row.put("status_at", now);
        yield row;
      }
      case "outbox_event" -> {
        Map<String, @Nullable Object> row = new LinkedHashMap<>();
        row.put("event_id", IDS.next());
        row.put("organization_id", tenant.organizationId());
        row.put("account_id", tenant.accountId());
        row.put("environment", tenant.environment());
        row.put("envelope_id", ENVELOPES.get(parents).envelope());
        row.put("sequence", 1L + Math.floorMod(IDS.next().getLeastSignificantBits(), 1_000_000L));
        row.put("type", "envelope.created");
        row.put("created_at", now);
        row.put("payload", outboxPayload(row));
        yield row;
      }
      case "job" -> {
        Map<String, @Nullable Object> row = new LinkedHashMap<>();
        row.put("id", IDS.next());
        row.put("organization_id", tenant.organizationId());
        row.put("account_id", tenant.accountId());
        row.put("environment", tenant.environment());
        row.put("type", "test.environment");
        row.put("max_attempts", 3);
        row.put("run_at", now);
        row.put("created_at", now);
        yield row;
      }
      default -> {
        Ids mothers = ENVELOPES.get(parents);
        Ids fresh = EnvelopeFixtures.newIds(IDS, LOCATIONS.get(parents.environment()));
        Map<String, @Nullable Object> row = EnvelopeFixtures.defaults(name, fresh, tenant, now);
        row.computeIfPresent("envelope_id", (key, value) -> mothers.envelope());
        row.computeIfPresent("document_id", (key, value) -> mothers.document());
        row.computeIfPresent("signer_id", (key, value) -> mothers.signer());
        row.computeIfPresent("signing_link_id", (key, value) -> mothers.link());
        row.computeIfPresent("storage_location_id", (key, value) -> mothers.storageLocation());
        if (name.equals("document")) {
          Ids spare = EnvelopeFixtures.newIds(IDS, LOCATIONS.get(parents.environment()));
          EnvelopeFixtures.insert(
              admin, "file", EnvelopeFixtures.defaults("file", spare, parents, now));
          row.put("file_id", spare.file());
          row.put("position", 1);
        }
        if (name.equals("signing_link")) {
          row.put("origin", "platform_invite");
        }
        yield row;
      }
    };
  }

  /** SQLSTATE e restrição do {@code INSERT}, ou {@code ok}, com savepoint. */
  private static String insertState(
      Connection connection, String table, Map<String, @Nullable Object> row) throws SQLException {
    var savepoint = connection.setSavepoint();
    try {
      EnvelopeFixtures.insert(
          connection, table.substring("public.".length()), withArrays(connection, row));
      return "ok";
    } catch (PSQLException e) {
      connection.rollback(savepoint);
      String constraint =
          e.getServerErrorMessage() == null ? null : e.getServerErrorMessage().getConstraint();
      return e.getSQLState() + (constraint == null ? "" : " " + constraint);
    }
  }

  /** Lista de texto do PostgreSQL, criada pela conexão na hora do {@code INSERT}. */
  private record PgTextArray(List<String> values) {}

  private static Map<String, @Nullable Object> withArrays(
      Connection connection, Map<String, @Nullable Object> row) throws SQLException {
    Map<String, @Nullable Object> converted = new LinkedHashMap<>();
    for (Map.Entry<String, @Nullable Object> entry : row.entrySet()) {
      Object value = entry.getValue();
      converted.put(
          entry.getKey(),
          value instanceof PgTextArray array
              ? connection.createArrayOf("text", array.values().toArray())
              : value);
    }
    return converted;
  }

  private static Map<String, @Nullable Object> auditRow(Tenant tenant) {
    Map<String, @Nullable Object> row = new LinkedHashMap<>();
    row.put("environment", tenant.environment());
    row.put("organization_id", tenant.organizationId());
    row.put("account_id", tenant.accountId());
    return row;
  }

  /** Payload do outbox só com os ids, iguais às colunas da linha. */
  private static org.postgresql.util.PGobject outboxPayload(Map<String, @Nullable Object> row)
      throws SQLException {
    return jsonb(
        EnvelopeFixtures.outboxPayload(
            (UUID) row.get("event_id"),
            (String) row.get("type"),
            (UUID) row.get("envelope_id"),
            (UUID) row.get("account_id")));
  }

  private static org.postgresql.util.PGobject jsonb(String value) throws SQLException {
    org.postgresql.util.PGobject json = new org.postgresql.util.PGobject();
    json.setType("jsonb");
    json.setValue(value);
    return json;
  }

  /**
   * Cabeça e primeiro evento da trilha da conta do tenant, gravados pelo administrador com os
   * gatilhos de usuário desligados só nesta transação: o teste prova a política, não o
   * encadeamento.
   */
  private static void insertAuditRows(Connection admin, Tenant tenant) throws SQLException {
    String hash = EnvelopeFixtures.hex(EnvelopeFixtures.randomBytes(32));
    Map<String, @Nullable Object> chain = auditRow(tenant);
    chain.put("scope_type", "account");
    chain.put("scope_id", tenant.accountId());
    chain.put("last_seq", 1L);
    chain.put("last_hash", hash);
    Map<String, @Nullable Object> event = auditRow(tenant);
    event.put("scope_type", "account");
    event.put("scope_id", tenant.accountId());
    event.put("seq", 1L);
    event.put("hash", hash);
    event.put("event_type", "test.environment");
    event.put("occurred_at", CLOCK.instant());
    event.put("actor_type", "platform");
    event.put("actor_id", "test");
    event.put("payload", jsonb("{}"));
    admin.setAutoCommit(false);
    try (Statement statement = admin.createStatement()) {
      statement.execute("ALTER TABLE public.audit_chain DISABLE TRIGGER USER");
      statement.execute("ALTER TABLE public.audit_event DISABLE TRIGGER USER");
      EnvelopeFixtures.insert(admin, "audit_chain", chain);
      EnvelopeFixtures.insert(admin, "audit_event", event);
      statement.execute("ALTER TABLE public.audit_chain ENABLE TRIGGER USER");
      statement.execute("ALTER TABLE public.audit_event ENABLE TRIGGER USER");
    }
    admin.commit();
    admin.setAutoCommit(true);
  }

  /** Registro de idempotência de dono conta, com chave e pedido sorteados. */
  private static Map<String, @Nullable Object> idempotencyRow(Tenant tenant, Instant now) {
    Map<String, @Nullable Object> row = new LinkedHashMap<>();
    row.put("id", IDS.next());
    row.put("organization_id", tenant.organizationId());
    row.put("account_id", tenant.accountId());
    row.put("environment", tenant.environment());
    row.put("owner_type", "account");
    row.put("owner_id", tenant.accountId());
    row.put("method", "POST");
    row.put("route", "/v1/test");
    row.put("idempotency_key_sha256", EnvelopeFixtures.randomBytes(32));
    row.put("request_sha256", EnvelopeFixtures.randomBytes(32));
    row.put("resource_type", "test_resource");
    row.put("resource_id", IDS.next());
    row.put("status_http", (short) 201);
    row.put("created_at", now);
    row.put("expires_at", now.plus(java.time.Duration.ofHours(24)));
    return row;
  }

  private static void insertJob(Connection admin, Tenant tenant, UUID id) throws SQLException {
    try (PreparedStatement statement =
        admin.prepareStatement(
            "INSERT INTO public.job (id, organization_id, account_id, environment, type,"
                + " max_attempts, run_at, created_at) VALUES (?, ?, ?, ?, 'test.environment', 3,"
                + " now(), now())")) {
      statement.setObject(1, id);
      statement.setObject(2, tenant.organizationId());
      statement.setObject(3, tenant.accountId(), Types.OTHER);
      statement.setString(4, tenant.environment());
      statement.executeUpdate();
    }
  }
}
