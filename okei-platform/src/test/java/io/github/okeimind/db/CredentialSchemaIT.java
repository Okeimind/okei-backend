package io.github.okeimind.db;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.db.CredentialFixtures.Credential;
import io.github.okeimind.db.CredentialFixtures.Spec;
import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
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
 * Tabela {@code api_credential} e função {@code resolve_credential}: colunas fixas, segredo em
 * nenhuma coluna, isolamento por RLS como {@code app_api}, chave composta, grants por coluna e o
 * que a função devolve para cada estado da credencial.
 *
 * <p>Duas organizações com contas irmãs, produção e sandbox, e uma terceira organização desativada.
 * As credenciais nascem pelo gerador de produção a cada execução e são gravadas pelo administrador.
 */
@Testcontainers
class CredentialSchemaIT {

  private static final String PRODUCTION = "production";
  private static final String SANDBOX = "sandbox";
  private static final Instant CREATED = Instant.parse("2026-03-02T12:00:00Z");
  private static final Instant PAST = Instant.parse("2020-01-01T00:00:00Z");
  private static final Instant FUTURE = Instant.parse("2099-01-01T00:00:00Z");

  private static final UUID ORG_X = UUID.randomUUID();
  private static final UUID ORG_Y = UUID.randomUUID();
  private static final UUID ORG_OFF = UUID.randomUUID();
  private static final UUID X_PROD_A = UUID.randomUUID();
  private static final UUID X_PROD_B = UUID.randomUUID();
  private static final UUID X_PROD_OFF = UUID.randomUUID();
  private static final UUID X_SANDBOX = UUID.randomUUID();
  private static final UUID Y_PROD = UUID.randomUUID();
  private static final UUID OFF_PROD = UUID.randomUUID();

  /** Colunas de api_credential, em ordem, com o tipo e a nulidade. Lista fixa no teste. */
  private static final List<String> COLUMNS =
      List.of(
          "id uuid not null",
          "organization_id uuid not null",
          "account_id uuid null",
          "environment text not null",
          "name text not null",
          "key_id text not null",
          "secret_sha256 bytea not null",
          "scopes text[] not null",
          "expires_at timestamp with time zone null",
          "revoked_at timestamp with time zone null",
          "last_used_at timestamp with time zone null",
          "created_at timestamp with time zone not null",
          "created_by uuid null");

  /** Colunas que app_api lê: todas menos o hash. Lista fixa no teste. */
  private static final List<String> API_READABLE_COLUMNS =
      List.of(
          "id",
          "organization_id",
          "account_id",
          "environment",
          "name",
          "key_id",
          "scopes",
          "expires_at",
          "revoked_at",
          "last_used_at",
          "created_at",
          "created_by");

  /** Colunas que app_api insere: todas menos a revogação e o último uso. Lista fixa no teste. */
  private static final List<String> API_INSERTABLE_COLUMNS =
      List.of(
          "id",
          "organization_id",
          "account_id",
          "environment",
          "name",
          "key_id",
          "secret_sha256",
          "scopes",
          "expires_at",
          "created_at",
          "created_by");

  /** As únicas colunas que app_api muda. Lista fixa no teste. */
  private static final List<String> API_UPDATABLE_COLUMNS = List.of("revoked_at", "last_used_at");

  /** Colunas devolvidas pela resolve_credential, em ordem. Lista fixa no teste. */
  private static final List<String> RESOLVED_COLUMNS =
      List.of(
          "id",
          "organization_id",
          "account_id",
          "environment",
          "secret_sha256",
          "scopes",
          "expires_at",
          "account_status",
          "organization_status");

  private static final List<String> RUNTIME_ROLES =
      List.of("app_api", "app_worker", "app_seal", "app_validator");

  private static final List<String> PRIVILEGES =
      List.of("SELECT", "INSERT", "UPDATE", "DELETE", "TRUNCATE", "REFERENCES", "TRIGGER");

  @Container private static final PostgreSQLContainer POSTGRES = MigratedPostgres.newContainer();

  private static MigratedPostgres database;

  private static Credential xA;
  private static Credential xB;
  private static Credential xOrg;
  private static Credential xOrgSandbox;
  private static Credential xSandbox;
  private static Credential yAccount;
  private static Credential yOrg;
  private static Credential revoked;
  private static Credential expired;
  private static Credential expiring;
  private static Credential accountOff;
  private static Credential organizationOffAccount;
  private static Credential organizationOffOrg;
  private static List<Credential> all;

  @BeforeAll
  static void createTenantsAndCredentials() throws SQLException {
    database = MigratedPostgres.migrate(POSTGRES);
    try (Connection admin = database.admin()) {
      TenantFixtures.createOrganization(admin, ORG_X, "organization x", CREATED);
      TenantFixtures.createOrganization(admin, ORG_Y, "organization y", CREATED);
      TenantFixtures.createOrganization(admin, ORG_OFF, "organization off", CREATED);
      TenantFixtures.createAccount(admin, X_PROD_A, ORG_X, PRODUCTION, "x a", CREATED);
      TenantFixtures.createAccount(admin, X_PROD_B, ORG_X, PRODUCTION, "x b", CREATED);
      TenantFixtures.createAccount(admin, X_PROD_OFF, ORG_X, PRODUCTION, "x off", CREATED);
      TenantFixtures.createAccount(admin, X_SANDBOX, ORG_X, SANDBOX, "x sandbox", CREATED);
      TenantFixtures.createAccount(admin, Y_PROD, ORG_Y, PRODUCTION, "y", CREATED);
      TenantFixtures.createAccount(admin, OFF_PROD, ORG_OFF, PRODUCTION, "off", CREATED);
      try (Statement statement = admin.createStatement()) {
        statement.execute(
            "UPDATE public.account SET status = 'deactivated' WHERE id = '" + X_PROD_OFF + "'");
        statement.execute(
            "UPDATE public.organization SET status = 'deactivated' WHERE id = '" + ORG_OFF + "'");
      }

      xA = CredentialFixtures.create(admin, Spec.of(ORG_X, X_PROD_A, PRODUCTION, CREATED));
      xB = CredentialFixtures.create(admin, Spec.of(ORG_X, X_PROD_B, PRODUCTION, CREATED));
      xOrg = CredentialFixtures.create(admin, Spec.of(ORG_X, null, PRODUCTION, CREATED));
      xOrgSandbox = CredentialFixtures.create(admin, Spec.of(ORG_X, null, SANDBOX, CREATED));
      xSandbox = CredentialFixtures.create(admin, Spec.of(ORG_X, X_SANDBOX, SANDBOX, CREATED));
      yAccount = CredentialFixtures.create(admin, Spec.of(ORG_Y, Y_PROD, PRODUCTION, CREATED));
      yOrg = CredentialFixtures.create(admin, Spec.of(ORG_Y, null, PRODUCTION, CREATED));
      revoked =
          CredentialFixtures.create(
              admin, Spec.of(ORG_X, X_PROD_A, PRODUCTION, CREATED).revokedAt(CREATED));
      expired =
          CredentialFixtures.create(
              admin, Spec.of(ORG_X, X_PROD_A, PRODUCTION, CREATED).expiringAt(PAST));
      expiring =
          CredentialFixtures.create(
              admin, Spec.of(ORG_X, X_PROD_A, PRODUCTION, CREATED).expiringAt(FUTURE));
      accountOff =
          CredentialFixtures.create(admin, Spec.of(ORG_X, X_PROD_OFF, PRODUCTION, CREATED));
      organizationOffAccount =
          CredentialFixtures.create(admin, Spec.of(ORG_OFF, OFF_PROD, PRODUCTION, CREATED));
      organizationOffOrg =
          CredentialFixtures.create(admin, Spec.of(ORG_OFF, null, PRODUCTION, CREATED));
    }
    all =
        List.of(
            xA,
            xB,
            xOrg,
            xOrgSandbox,
            xSandbox,
            yAccount,
            yOrg,
            revoked,
            expired,
            expiring,
            accountOff,
            organizationOffAccount,
            organizationOffOrg);
  }

  // Esquema

  @Test
  void columnsAreTheFixedListAndOnlyTheHashOfTheSecretIsStored() throws SQLException {
    try (Connection admin = database.admin()) {
      assertThat(
              strings(
                  admin,
                  """
                  SELECT a.attname || ' ' || pg_catalog.format_type(a.atttypid, a.atttypmod)
                         || CASE WHEN a.attnotnull THEN ' not null' ELSE ' null' END
                    FROM pg_catalog.pg_attribute a
                   WHERE a.attrelid = 'public.api_credential'::regclass
                     AND a.attnum > 0 AND NOT a.attisdropped
                   ORDER BY a.attnum
                  """))
          .containsExactlyElementsOf(COLUMNS);
      assertThat(
              strings(
                  admin,
                  """
                  SELECT a.attname
                    FROM pg_catalog.pg_attribute a
                    JOIN pg_catalog.pg_type t ON t.oid = a.atttypid
                   WHERE a.attrelid = 'public.api_credential'::regclass
                     AND a.attnum > 0 AND NOT a.attisdropped
                     AND (t.typcategory = 'S' OR t.typname IN ('json', 'jsonb', '_json', '_jsonb')
                          OR t.typelem IN (SELECT oid FROM pg_catalog.pg_type
                                            WHERE typcategory = 'S'))
                   ORDER BY a.attnum
                  """))
          .as("colunas de texto")
          .containsExactly("environment", "name", "key_id", "scopes");
    }
  }

  static Stream<Arguments> hashSizes() {
    return Stream.of(
        Arguments.of(0, "23514"),
        Arguments.of(31, "23514"),
        Arguments.of(33, "23514"),
        Arguments.of(64, "23514"),
        Arguments.of(32, "inserted"));
  }

  @ParameterizedTest(name = "hash de {0} bytes: {1}")
  @MethodSource("hashSizes")
  void hashOfTheSecretHasExactly32Bytes(int size, String outcome) throws SQLException {
    assertThat(adminInsert(Spec.of(ORG_X, X_PROD_A, PRODUCTION, CREATED), randomKeyId(), size))
        .isEqualTo(outcome);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "",
        "0123456789abcdef0123456789abcde",
        "0123456789abcdef0123456789abcdef0",
        "0123456789ABCDEF0123456789ABCDEF",
        "0123456789abcdef0123456789abcdeg",
        "ak_live_0123456789abcdef01234567"
      })
  void keyIdOutsideTheFormatIsRefused(String keyId) throws SQLException {
    assertThat(adminInsert(Spec.of(ORG_X, X_PROD_A, PRODUCTION, CREATED), keyId, 32))
        .isEqualTo("23514");
  }

  @Test
  void keyIdIsUnique() throws SQLException {
    assertThat(adminInsert(Spec.of(ORG_Y, Y_PROD, PRODUCTION, CREATED), xA.keyId(), 32))
        .isEqualTo("23505");
  }

  @Test
  void organizationOnlyScopeIsRefusedOnAnAccountCredential() throws SQLException {
    Spec account = Spec.of(ORG_X, X_PROD_A, PRODUCTION, CREATED);
    Spec organization = Spec.of(ORG_X, null, PRODUCTION, CREATED);

    assertThat(
            adminInsert(
                account.withScopes(List.of("envelopes:read", "accounts:manage")),
                randomKeyId(),
                32))
        .isEqualTo("23514");
    assertThat(
            adminInsert(
                organization.withScopes(List.of("envelopes:read", "accounts:manage")),
                randomKeyId(),
                32))
        .isEqualTo("inserted");
    assertThat(adminInsert(account.withScopes(List.of()), randomKeyId(), 32)).isEqualTo("23514");
    assertThat(
            adminInsert(
                account.withScopes(Arrays.asList("envelopes:read", null)), randomKeyId(), 32))
        .isEqualTo("23514");
  }

  /**
   * O segredo e a chave inteira não estão em nenhuma coluna de nenhuma tabela de aplicação, nem os
   * bytes do segredo em hexadecimal. O hash e o key_id estão: a varredura acha o que existe. Uma
   * isca que grava o segredo no nome de uma credencial, numa transação desfeita, é achada.
   */
  @Test
  void secretAndKeyAreFoundInNoColumnOfAnyTable() throws SQLException {
    try (Connection admin = database.admin()) {
      assertThat(applicationTables(admin)).contains("public.api_credential", "public.account");
      for (Credential credential : all) {
        for (String value : sensitiveValues(credential)) {
          assertThat(tablesContaining(admin, value)).as("valor sensível").isEmpty();
        }
        assertThat(tablesContaining(admin, HexFormat.of().formatHex(credential.secretHash())))
            .as("o hash está guardado")
            .containsExactly("public.api_credential");
        assertThat(tablesContaining(admin, credential.keyId()))
            .as("o key_id está guardado")
            .containsExactly("public.api_credential");
      }

      admin.setAutoCommit(false);
      try (PreparedStatement statement =
          admin.prepareStatement("UPDATE public.api_credential SET name = ? WHERE id = ?")) {
        statement.setString(1, "copy " + xB.secret());
        statement.setObject(2, xB.id());
        statement.executeUpdate();
        assertThat(tablesContaining(admin, xB.secret())).containsExactly("public.api_credential");
      } finally {
        admin.rollback();
      }
    }
  }

  private static List<String> sensitiveValues(Credential credential) {
    byte[] secretBytes = Base64.getUrlDecoder().decode(credential.secret());
    return List.of(
        credential.key(),
        credential.secret(),
        credential.key().substring(0, credential.key().indexOf('.')) + "." + credential.secret(),
        HexFormat.of().formatHex(secretBytes),
        Base64.getEncoder().encodeToString(secretBytes));
  }

  private static List<String> applicationTables(Connection admin) throws SQLException {
    return strings(
        admin,
        """
        SELECT n.nspname || '.' || c.relname
          FROM pg_catalog.pg_class c
          JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
         WHERE c.relkind IN ('r', 'p')
           AND n.nspname NOT IN ('pg_catalog', 'information_schema')
           AND n.nspname NOT LIKE 'pg\\_%'
         ORDER BY 1
        """);
  }

  /** Tabelas com alguma linha cujo texto contém o valor, sem diferença de maiúsculas. */
  private static List<String> tablesContaining(Connection admin, String value) throws SQLException {
    List<String> found = new ArrayList<>();
    for (String table : applicationTables(admin)) {
      try (PreparedStatement statement =
          admin.prepareStatement(
              "SELECT count(*) FROM " + table + " t WHERE strpos(lower(t::text), lower(?)) > 0")) {
        statement.setString(1, value);
        try (ResultSet result = statement.executeQuery()) {
          result.next();
          if (result.getLong(1) > 0) {
            found.add(table);
          }
        }
      }
    }
    return found;
  }

  // Isolamento como app_api

  @Test
  void accountScopeSeesOnlyTheCredentialsOfItsOwnAccount() throws SQLException {
    assertThat(visibleTo("account", PRODUCTION, ORG_X, X_PROD_A))
        .containsExactlyInAnyOrder(xA.id(), revoked.id(), expired.id(), expiring.id());
    assertThat(visibleTo("account", PRODUCTION, ORG_X, X_PROD_B)).containsExactly(xB.id());
  }

  @Test
  void orgScopeSeesTheCredentialsOfItsOrganizationInTheContextEnvironment() throws SQLException {
    assertThat(visibleTo("org", PRODUCTION, ORG_X, null))
        .containsExactlyInAnyOrder(
            xA.id(),
            xB.id(),
            xOrg.id(),
            revoked.id(),
            expired.id(),
            expiring.id(),
            accountOff.id());
    assertThat(visibleTo("org", PRODUCTION, ORG_Y, null))
        .containsExactlyInAnyOrder(yAccount.id(), yOrg.id());
  }

  @Test
  void productionAndSandboxDoNotSeeEachOther() throws SQLException {
    assertThat(visibleTo("org", SANDBOX, ORG_X, null))
        .containsExactlyInAnyOrder(xOrgSandbox.id(), xSandbox.id());
    assertThat(visibleTo("account", SANDBOX, ORG_X, X_SANDBOX)).containsExactly(xSandbox.id());
    assertThat(visibleTo("account", PRODUCTION, ORG_X, X_SANDBOX)).isEmpty();
    assertThat(visibleTo("account", SANDBOX, ORG_X, X_PROD_A)).isEmpty();
  }

  @Test
  void contextWithTheOrganizationOfOneAndTheAccountOfAnotherSeesNothing() throws SQLException {
    assertThat(visibleTo("account", PRODUCTION, ORG_X, Y_PROD)).isEmpty();
    assertThat(visibleTo("account", PRODUCTION, ORG_Y, X_PROD_A)).isEmpty();
  }

  static Stream<Arguments> incompleteContexts() {
    return Stream.of(
        Arguments.of("sem contexto", Map.of(), false),
        Arguments.of(
            "sem a marca da transação",
            Map.of("app.scope", "org", "app.env", PRODUCTION, "app.org_id", ORG_X.toString()),
            false),
        Arguments.of(
            "sem escopo", Map.of("app.env", PRODUCTION, "app.org_id", ORG_X.toString()), true),
        Arguments.of(
            "sem ambiente", Map.of("app.scope", "org", "app.org_id", ORG_X.toString()), true),
        Arguments.of("sem organização", Map.of("app.scope", "org", "app.env", PRODUCTION), true),
        Arguments.of(
            "escopo account sem conta",
            Map.of("app.scope", "account", "app.env", PRODUCTION, "app.org_id", ORG_X.toString()),
            true),
        Arguments.of(
            "escopo desconhecido",
            Map.of("app.scope", "all", "app.env", PRODUCTION, "app.org_id", ORG_X.toString()),
            true));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("incompleteContexts")
  void noContextOrIncompleteContextSeesNothingWithoutError(
      String description, Map<String, String> variables, boolean marked) throws SQLException {
    try (Connection api = database.connectAs("app_api")) {
      api.setAutoCommit(false);
      try {
        setLocal(api, variables);
        if (marked) {
          setLocal(api, Map.of("app.xact_id", single(api, "SELECT pg_current_xact_id()::text")));
        }
        assertThat(strings(api, "SELECT id::text FROM public.api_credential")).isEmpty();
      } finally {
        api.rollback();
      }
    }
  }

  @Test
  void accountScopeCannotWriteAnOrganizationCredentialNorOneOfASiblingAccount()
      throws SQLException {
    Context accountA = api -> openContext(api, "account", PRODUCTION, ORG_X, X_PROD_A);

    assertThat(insertAsApi(accountA, Spec.of(ORG_X, null, PRODUCTION, CREATED)))
        .isEqualTo("42501 rls");
    assertThat(insertAsApi(accountA, Spec.of(ORG_X, X_PROD_B, PRODUCTION, CREATED)))
        .isEqualTo("42501 rls");
    assertThat(insertAsApi(accountA, Spec.of(ORG_Y, Y_PROD, PRODUCTION, CREATED)))
        .isEqualTo("42501 rls");
    assertThat(insertAsApi(accountA, Spec.of(ORG_X, X_PROD_A, PRODUCTION, CREATED)))
        .as("controle: a própria conta grava")
        .isEqualTo("inserted");
  }

  @Test
  void orgScopeCannotWriteInAnotherOrganizationNorInAnotherEnvironment() throws SQLException {
    Context orgX = api -> openContext(api, "org", PRODUCTION, ORG_X, null);

    assertThat(insertAsApi(orgX, Spec.of(ORG_Y, null, PRODUCTION, CREATED))).isEqualTo("42501 rls");
    assertThat(insertAsApi(orgX, Spec.of(ORG_X, null, SANDBOX, CREATED))).isEqualTo("42501 rls");
    assertThat(insertAsApi(orgX, Spec.of(ORG_X, null, PRODUCTION, CREATED)))
        .as("controle: a própria organização grava")
        .isEqualTo("inserted");
  }

  /**
   * Com o organization_id de X e a conta de Y, a política aceita a linha no escopo org de X; a
   * chave composta recusa com o mesmo SQLSTATE e a mesma mensagem, sem os ids, de uma conta que não
   * existe. A conta de X no outro ambiente também é recusada.
   */
  @Test
  void credentialWithTheAccountOfAnotherOrganizationIsRefusedLikeAMissingAccount()
      throws SQLException {
    Context orgX = api -> openContext(api, "org", PRODUCTION, ORG_X, null);

    SQLException otherOrganization =
        insertErrorAsApi(orgX, Spec.of(ORG_X, Y_PROD, PRODUCTION, CREATED));
    SQLException missingAccount =
        insertErrorAsApi(orgX, Spec.of(ORG_X, UUID.randomUUID(), PRODUCTION, CREATED));
    SQLException otherEnvironment =
        insertErrorAsApi(orgX, Spec.of(ORG_X, X_SANDBOX, PRODUCTION, CREATED));

    assertThat(otherOrganization.getSQLState()).isEqualTo("23503");
    assertThat(missingAccount.getSQLState()).isEqualTo("23503");
    assertThat(otherEnvironment.getSQLState()).isEqualTo("23503");
    assertThat(withoutIds(otherOrganization.getMessage()))
        .isEqualTo(withoutIds(missingAccount.getMessage()))
        .isEqualTo(withoutIds(otherEnvironment.getMessage()))
        .contains("api_credential_account_fkey");
  }

  @Test
  void organizationCredentialOfAMissingOrganizationIsRefusedByTheOrganizationKey()
      throws SQLException {
    UUID missing = UUID.randomUUID();
    Context orgMissing = api -> openContext(api, "org", PRODUCTION, missing, null);

    SQLException error = insertErrorAsApi(orgMissing, Spec.of(missing, null, PRODUCTION, CREATED));

    assertThat(error.getSQLState()).isEqualTo("23503");
    assertThat(error.getMessage()).contains("api_credential_organization_id_fkey");
  }

  @Test
  void apiReadsEveryColumnButTheHash() throws SQLException {
    try (Connection api = database.connectAs("app_api")) {
      api.setAutoCommit(false);
      try {
        openContext(api, "org", PRODUCTION, ORG_X, null);
        assertThat(
                strings(
                    api,
                    "SELECT count(*)::text FROM (SELECT "
                        + String.join(", ", API_READABLE_COLUMNS)
                        + " FROM public.api_credential) c"))
            .containsExactly("7");
      } finally {
        api.rollback();
      }
      for (String query :
          List.of(
              "SELECT secret_sha256 FROM public.api_credential",
              "SELECT * FROM public.api_credential",
              "SELECT c FROM public.api_credential c",
              "SELECT count(*) FROM public.api_credential WHERE secret_sha256 IS NOT NULL")) {
        api.setAutoCommit(false);
        try {
          openContext(api, "org", PRODUCTION, ORG_X, null);
          assertThat(sqlStateOf(api, query)).as(query).isEqualTo("42501");
        } finally {
          api.rollback();
        }
      }
    }
  }

  /** Privilégios de cada papel de runtime em api_credential, por coluna e por tabela. */
  private static List<String> runtimePrivileges(Connection connection) throws SQLException {
    try (PreparedStatement statement =
        connection.prepareStatement(
            """
            SELECT role_name || ' ' || privilege || ' ' || a.attname
              FROM unnest(?::text[]) AS role_name,
                   unnest(ARRAY['SELECT', 'INSERT', 'UPDATE', 'REFERENCES']) AS privilege,
                   pg_catalog.pg_attribute a
             WHERE a.attrelid = 'public.api_credential'::regclass
               AND a.attnum > 0 AND NOT a.attisdropped
               AND pg_catalog.has_column_privilege(role_name, a.attrelid, a.attnum, privilege)
            UNION ALL
            SELECT role_name || ' ' || privilege || ' table'
              FROM unnest(?::text[]) AS role_name, unnest(?::text[]) AS privilege
             WHERE pg_catalog.has_table_privilege(role_name, 'public.api_credential', privilege)
             ORDER BY 1
            """)) {
      statement.setArray(1, connection.createArrayOf("text", RUNTIME_ROLES.toArray()));
      statement.setArray(2, connection.createArrayOf("text", RUNTIME_ROLES.toArray()));
      statement.setArray(3, connection.createArrayOf("text", PRIVILEGES.toArray()));
      return strings(statement);
    }
  }

  private static List<String> expectedRuntimePrivileges() {
    return Stream.of(
            API_READABLE_COLUMNS.stream().map(column -> "app_api SELECT " + column),
            API_INSERTABLE_COLUMNS.stream().map(column -> "app_api INSERT " + column),
            API_UPDATABLE_COLUMNS.stream().map(column -> "app_api UPDATE " + column))
        .flatMap(columns -> columns)
        .sorted()
        .toList();
  }

  @Test
  void onlyTheApiHasPrivilegesAndOnlyOverTheListedColumns() throws SQLException {
    try (Connection admin = database.admin()) {
      assertThat(runtimePrivileges(admin)).containsExactlyElementsOf(expectedRuntimePrivileges());
    }
  }

  @Test
  void privilegeCheckPointsToTheHashAndToWrites() throws SQLException {
    try (Connection admin = database.admin()) {
      admin.setAutoCommit(false);
      try (Statement statement = admin.createStatement()) {
        statement.execute("GRANT SELECT (secret_sha256) ON public.api_credential TO app_api");
        statement.execute("GRANT UPDATE (revoked_at) ON public.api_credential TO app_worker");
        statement.execute("GRANT UPDATE (scopes) ON public.api_credential TO app_api");
        statement.execute("GRANT DELETE ON public.api_credential TO app_seal");

        List<String> expected = new ArrayList<>(expectedRuntimePrivileges());
        expected.add("app_api SELECT secret_sha256");
        expected.add("app_api UPDATE scopes");
        expected.add("app_seal DELETE table");
        expected.add("app_worker UPDATE revoked_at");
        expected.sort(null);
        assertThat(runtimePrivileges(admin)).containsExactlyElementsOf(expected);
      } finally {
        admin.rollback();
      }
    }
  }

  // resolve_credential

  @Test
  void resolveReturnsTheFixedColumnsOfAnAccountCredential() throws SQLException {
    Resolved resolved = resolveAsApi(xA.keyId());

    assertThat(resolved.columns()).containsExactlyElementsOf(RESOLVED_COLUMNS);
    assertThat(resolved.rows()).hasSize(1);
    Map<String, Object> row = resolved.rows().getFirst();
    assertThat(row.get("id")).isEqualTo(xA.id());
    assertThat(row.get("organization_id")).isEqualTo(ORG_X);
    assertThat(row.get("account_id")).isEqualTo(X_PROD_A);
    assertThat(row.get("environment")).isEqualTo(PRODUCTION);
    assertThat((byte[]) row.get("secret_sha256")).isEqualTo(xA.secretHash());
    assertThat(row.get("scopes")).isEqualTo(List.of("envelopes:read", "envelopes:write"));
    assertThat(row.get("expires_at")).isNull();
    assertThat(row.get("account_status")).isEqualTo("active");
    assertThat(row.get("organization_status")).isEqualTo("active");
  }

  @Test
  void organizationCredentialComesBackWithoutAccountNorAccountStatus() throws SQLException {
    Map<String, Object> row = resolveAsApi(xOrg.keyId()).rows().getFirst();

    assertThat(row.get("organization_id")).isEqualTo(ORG_X);
    assertThat(row.get("account_id")).isNull();
    assertThat(row.get("account_status")).isNull();
    assertThat(row.get("organization_status")).isEqualTo("active");
    assertThat(row.get("scopes")).isEqualTo(List.of("accounts:manage", "envelopes:read"));
  }

  @Test
  void expiredCredentialComesBackWithItsExpirationForTheApplicationToCheck() throws SQLException {
    assertThat(resolveAsApi(expired.keyId()).rows())
        .singleElement()
        .satisfies(row -> assertThat(row.get("expires_at")).isEqualTo(Timestamp.from(PAST)));
    assertThat(resolveAsApi(expiring.keyId()).rows())
        .singleElement()
        .satisfies(row -> assertThat(row.get("expires_at")).isEqualTo(Timestamp.from(FUTURE)));
  }

  @Test
  void deactivatedAccountAndOrganizationComeBackWithTheirStatus() throws SQLException {
    assertThat(statusOf(accountOff)).isEqualTo("deactivated active");
    assertThat(statusOf(organizationOffAccount)).isEqualTo("active deactivated");
    assertThat(statusOf(organizationOffOrg)).isEqualTo("null deactivated");
  }

  private static String statusOf(Credential credential) throws SQLException {
    Map<String, Object> row = resolveAsApi(credential.keyId()).rows().getFirst();
    return row.get("account_status") + " " + row.get("organization_status");
  }

  /** Cada credencial volta com o ambiente dela, o mesmo do prefixo da chave. */
  @Test
  void everyCredentialComesBackWithTheEnvironmentOfItsKeyPrefix() throws SQLException {
    for (Credential credential : all) {
      if (credential == revoked) {
        continue;
      }
      String environment =
          (String) resolveAsApi(credential.keyId()).rows().getFirst().get("environment");
      assertThat(environment).isEqualTo(credential.environment());
      assertThat(credential.key())
          .startsWith(PRODUCTION.equals(environment) ? "ak_live_" : "ak_test_");
    }
    assertThat(resolveAsApi(xSandbox.keyId()).rows().getFirst().get("environment"))
        .isEqualTo(SANDBOX);
  }

  /**
   * Credencial revogada, key_id desconhecido e entradas malformadas dão a mesma resposta: as mesmas
   * colunas, zero linhas e nenhum erro.
   */
  @Test
  void revokedUnknownAndMalformedKeyIdsGetTheSameEmptyAnswer() throws SQLException {
    Resolved reference = resolveAsApi(revoked.keyId());
    assertThat(reference.columns()).containsExactlyElementsOf(RESOLVED_COLUMNS);
    assertThat(reference.rows()).isEmpty();

    List<String> probes =
        List.of(
            randomKeyId(),
            "",
            "x",
            xA.keyId().toUpperCase(java.util.Locale.ROOT),
            xA.keyId() + " ",
            " " + xA.keyId(),
            xA.keyId().substring(1),
            xA.key(),
            xA.secret(),
            "' OR '1'='1",
            xA.keyId() + "' OR '1'='1",
            "%",
            "_".repeat(32),
            "a".repeat(10_000));
    for (String probe : probes) {
      Resolved resolved = resolveAsApi(probe);
      assertThat(resolved.columns()).isEqualTo(reference.columns());
      assertThat(resolved.rows()).as("linhas").isEmpty();
    }
  }

  /** A função lê sem contexto e não depende do contexto aberto por quem chama. */
  @Test
  void resolveIgnoresTheTenantContextOfTheCaller() throws SQLException {
    try (Connection api = database.connectAs("app_api")) {
      api.setAutoCommit(false);
      try {
        openContext(api, "account", PRODUCTION, ORG_Y, Y_PROD);
        assertThat(
                strings(
                    api, "SELECT id::text FROM public.resolve_credential('" + xA.keyId() + "')"))
            .containsExactly(xA.id().toString());
      } finally {
        api.rollback();
      }
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"app_worker", "app_seal", "app_validator", "app_migrator"})
  void rolesOtherThanTheApiCannotCallResolve(String role) throws SQLException {
    try (Connection connection = database.connectAs(role)) {
      String state =
          sqlStateOf(connection, "SELECT id FROM public.resolve_credential('" + xA.keyId() + "')");
      assertThat(state).isEqualTo("42501");
    }
  }

  // Apoio

  /** Abre o contexto na transação da conexão. */
  @FunctionalInterface
  private interface Context {
    void open(Connection connection) throws SQLException;
  }

  private record Resolved(List<String> columns, List<Map<String, Object>> rows) {}

  private static Resolved resolveAsApi(String keyId) throws SQLException {
    try (Connection api = database.connectAs("app_api");
        PreparedStatement statement =
            api.prepareStatement("SELECT * FROM public.resolve_credential(?)")) {
      statement.setString(1, keyId);
      try (ResultSet result = statement.executeQuery()) {
        ResultSetMetaData metadata = result.getMetaData();
        List<String> columns = new ArrayList<>();
        for (int i = 1; i <= metadata.getColumnCount(); i++) {
          columns.add(metadata.getColumnName(i));
        }
        List<Map<String, Object>> rows = new ArrayList<>();
        while (result.next()) {
          Map<String, Object> row = new LinkedHashMap<>();
          for (String column : columns) {
            Object value = result.getObject(column);
            if (value instanceof Array array) {
              value = List.of((Object[]) array.getArray());
            }
            row.put(column, value);
          }
          rows.add(row);
        }
        return new Resolved(columns, rows);
      }
    }
  }

  private static List<UUID> visibleTo(
      String scope, String environment, UUID organizationId, @Nullable UUID accountId)
      throws SQLException {
    try (Connection api = database.connectAs("app_api")) {
      api.setAutoCommit(false);
      try {
        openContext(api, scope, environment, organizationId, accountId);
        return strings(api, "SELECT id::text FROM public.api_credential").stream()
            .map(UUID::fromString)
            .toList();
      } finally {
        api.rollback();
      }
    }
  }

  /** Grava como administrador numa transação desfeita e devolve o SQLSTATE ou {@code inserted}. */
  private static String adminInsert(Spec spec, String keyId, int hashSize) throws SQLException {
    try (Connection admin = database.admin()) {
      admin.setAutoCommit(false);
      try {
        CredentialFixtures.insert(admin, UUID.randomUUID(), spec, keyId, new byte[hashSize]);
        return "inserted";
      } catch (SQLException error) {
        return error.getSQLState();
      } finally {
        admin.rollback();
      }
    }
  }

  /**
   * Grava como app_api, com {@code INSERT} concedido só nesta transação, depois de abrir o
   * contexto. Devolve {@code 42501 rls} quando a política recusa, o SQLSTATE de outra recusa ou
   * {@code inserted}.
   */
  private static String insertAsApi(Context context, Spec spec) throws SQLException {
    try (Connection admin = database.admin()) {
      admin.setAutoCommit(false);
      try (Statement statement = admin.createStatement()) {
        statement.execute("GRANT INSERT ON public.api_credential TO app_api");
        statement.execute("SET LOCAL ROLE app_api");
      }
      context.open(admin);
      try {
        CredentialFixtures.insert(admin, UUID.randomUUID(), spec, randomKeyId(), new byte[32]);
        return "inserted";
      } catch (SQLException error) {
        String message = String.valueOf(error.getMessage());
        return error.getSQLState() + (message.contains("row-level security") ? " rls" : "");
      } finally {
        admin.rollback();
      }
    }
  }

  private static SQLException insertErrorAsApi(Context context, Spec spec) throws SQLException {
    try (Connection admin = database.admin()) {
      admin.setAutoCommit(false);
      try (Statement statement = admin.createStatement()) {
        statement.execute("GRANT INSERT ON public.api_credential TO app_api");
        statement.execute("SET LOCAL ROLE app_api");
      }
      context.open(admin);
      try {
        CredentialFixtures.insert(admin, UUID.randomUUID(), spec, randomKeyId(), new byte[32]);
      } catch (SQLException error) {
        return error;
      } finally {
        admin.rollback();
      }
    }
    throw new AssertionError("a credencial foi gravada");
  }

  private static String randomKeyId() {
    return UUID.randomUUID().toString().replace("-", "");
  }

  private static String withoutIds(@Nullable String message) {
    return String.valueOf(message)
        .replaceAll("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}", "<id>")
        .replaceAll("[0-9a-f]{32}", "<key>");
  }

  private static String sqlStateOf(Connection connection, String sql) {
    try (Statement statement = connection.createStatement()) {
      statement.executeQuery(sql).close();
      return "ok";
    } catch (SQLException error) {
      return String.valueOf(error.getSQLState());
    }
  }

  private static void openContext(
      Connection connection,
      String scope,
      String environment,
      UUID organizationId,
      @Nullable UUID accountId)
      throws SQLException {
    try (PreparedStatement statement =
        connection.prepareStatement("SELECT public.open_tenant_context(?, ?, ?, ?)")) {
      statement.setString(1, scope);
      statement.setString(2, environment);
      statement.setObject(3, organizationId, Types.OTHER);
      statement.setObject(4, accountId, Types.OTHER);
      statement.execute();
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

  private static String single(Connection connection, String sql) throws SQLException {
    List<String> values = strings(connection, sql);
    assertThat(values).hasSize(1);
    return values.getFirst();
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
