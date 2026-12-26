package io.github.okeimind.db;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.db.CredentialFixtures.Credential;
import io.github.okeimind.db.CredentialFixtures.Spec;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Escrita em {@code api_credential} com SQL direto, conectado como {@code app_api}, no escopo da
 * conta e no da organização: o que o papel não muda, o que ele não insere, e a revogação que não
 * volta. Depois de cada ataque a credencial continua resolvendo com os mesmos dados.
 */
@Testcontainers
class CredentialGrantsIT {

  private static final String PRODUCTION = "production";
  private static final String SANDBOX = "sandbox";
  private static final Instant CREATED = Instant.parse("2026-03-02T12:00:00Z");
  private static final String DENIED = "42501";
  private static final String FINAL = "CD001";

  private static final UUID ORG = UUID.randomUUID();
  private static final UUID OTHER_ORG = UUID.randomUUID();
  private static final UUID ACCOUNT = UUID.randomUUID();
  private static final UUID SIBLING = UUID.randomUUID();
  private static final UUID SANDBOX_ACCOUNT = UUID.randomUUID();
  private static final UUID OTHER_ACCOUNT = UUID.randomUUID();

  @Container private static final PostgreSQLContainer POSTGRES = MigratedPostgres.newContainer();

  private static MigratedPostgres database;

  private Credential ofAccount;
  private Credential ofOrganization;

  @BeforeAll
  static void createTenants() throws SQLException {
    database = MigratedPostgres.migrate(POSTGRES);
    try (Connection admin = database.admin()) {
      TenantFixtures.createOrganization(admin, ORG, "organization", CREATED);
      TenantFixtures.createOrganization(admin, OTHER_ORG, "other organization", CREATED);
      TenantFixtures.createAccount(admin, ACCOUNT, ORG, PRODUCTION, "account", CREATED);
      TenantFixtures.createAccount(admin, SIBLING, ORG, PRODUCTION, "sibling", CREATED);
      TenantFixtures.createAccount(admin, SANDBOX_ACCOUNT, ORG, SANDBOX, "sandbox", CREATED);
      TenantFixtures.createAccount(admin, OTHER_ACCOUNT, OTHER_ORG, PRODUCTION, "other", CREATED);
    }
  }

  @BeforeEach
  void createCredentials() throws SQLException {
    try (Connection admin = database.admin()) {
      ofAccount = CredentialFixtures.create(admin, Spec.of(ORG, ACCOUNT, PRODUCTION, CREATED));
      ofOrganization = CredentialFixtures.create(admin, Spec.of(ORG, null, PRODUCTION, CREATED));
    }
  }

  // Colunas que não mudam

  /** Cada troca que viraria escalada, nos dois escopos, recusada pelo grant de coluna. */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "scopes = ARRAY['accounts:manage']",
        "scopes = array_append(scopes, 'credentials:manage')",
        "secret_sha256 = sha256('forged')",
        "key_id = md5('forged')",
        "expires_at = NULL",
        "expires_at = '2099-01-01T00:00:00Z'",
        "name = 'other'",
        "created_at = now()",
        "account_id = NULL",
        "organization_id = organization_id",
        "environment = 'sandbox'",
        "id = gen_random_uuid()",
        "created_by = NULL",
        "created_by = id"
      })
  void noOtherColumnOfACredentialChanges(String assignment) throws SQLException {
    for (Credential credential : List.of(ofAccount, ofOrganization)) {
      List<String> before = resolved(credential);

      assertThat(updateAsApi(ownScope(credential), credential, assignment)).isEqualTo(DENIED);
      assertThat(updateAsApi(orgScope(), credential, assignment)).isEqualTo(DENIED);

      assertThat(resolved(credential)).isEqualTo(before).isNotEmpty();
    }
  }

  @Test
  void aCredentialDoesNotMoveToAnotherAccountNorDisappear() throws SQLException {
    assertThat(updateAsApi(orgScope(), ofAccount, "account_id = '" + SIBLING + "'"))
        .isEqualTo(DENIED);
    assertThat(asApi(orgScope(), "DELETE FROM public.api_credential")).isEqualTo(DENIED);
    assertThat(asApi(orgScope(), "TRUNCATE public.api_credential")).isEqualTo(DENIED);
    assertThat(resolved(ofAccount)).isNotEmpty();
  }

  @Test
  void anUpdateOutOfTheScopeReachesNoRow() throws SQLException {
    Scope sibling = new Scope("account", PRODUCTION, ORG, SIBLING);
    Scope otherOrganization = new Scope("org", PRODUCTION, OTHER_ORG, null);
    Scope otherEnvironment = new Scope("org", SANDBOX, ORG, null);

    for (String assignment : List.of("revoked_at = now()", "last_used_at = now()")) {
      for (Scope scope : List.of(sibling, otherOrganization, otherEnvironment)) {
        assertThat(updateAsApi(scope, ofAccount, assignment)).isEqualTo("0 rows");
        assertThat(updateAsApi(scope, ofOrganization, assignment)).isEqualTo("0 rows");
      }
      assertThat(updateAsApi(accountScope(), ofOrganization, assignment))
          .as("a conta não alcança a credencial da organização")
          .isEqualTo("0 rows");
      assertThat(updateAsApi(accountScope(), ofAccount, assignment))
          .as("controle: o próprio escopo")
          .isEqualTo("1 rows");
    }
  }

  // Revogação

  /** O gatilho vale para o app_api e para o administrador, que ignora grant e RLS. */
  @Test
  void aRecordedRevocationIsFinal() throws SQLException {
    assertThat(updateAsApi(accountScope(), ofAccount, "revoked_at = '2026-03-03T10:00:00Z'"))
        .isEqualTo("1 rows");
    assertThat(resolved(ofAccount)).as("revogada não resolve").isEmpty();

    for (String assignment :
        List.of(
            "revoked_at = NULL",
            "revoked_at = '2026-03-03T10:00:01Z'",
            "revoked_at = '2026-03-03T09:59:59Z'",
            "revoked_at = 'infinity'",
            "revoked_at = NULL, last_used_at = now()")) {
      assertThat(updateAsApi(accountScope(), ofAccount, assignment))
          .as(assignment)
          .isEqualTo(FINAL);
      assertThat(updateAsAdmin(ofAccount, assignment)).as(assignment).isEqualTo(FINAL);
    }

    assertThat(updateAsApi(accountScope(), ofAccount, "last_used_at = now()"))
        .as("o último uso ainda avança depois da revogação")
        .isEqualTo("1 rows");
    assertThat(resolved(ofAccount)).isEmpty();
  }

  @Test
  void theRefusalShowsNoDataOfTheRow() throws SQLException {
    updateAsApi(accountScope(), ofAccount, "revoked_at = now()");
    try (Connection admin = database.admin();
        Statement statement = admin.createStatement()) {
      statement.execute(
          "UPDATE public.api_credential SET revoked_at = NULL WHERE id = '" + ofAccount.id() + "'");
      throw new AssertionError("a revogação voltou");
    } catch (SQLException refused) {
      assertThat(refused.getSQLState()).isEqualTo(FINAL);
      assertThat(refused.getMessage())
          .contains("api_credential revocation is final")
          .doesNotContain(ofAccount.id().toString(), ofAccount.keyId());
    }
  }

  // Quem criou

  /** A chave não passa pela política: a conta não vê a credencial da organização que a criou. */
  @Test
  void theCreatorIsACredentialOfTheSameOrganizationAndEnvironment() throws SQLException {
    Credential otherOrganization;
    Credential otherEnvironment;
    try (Connection admin = database.admin()) {
      otherOrganization =
          CredentialFixtures.create(admin, Spec.of(OTHER_ORG, null, PRODUCTION, CREATED));
      otherEnvironment = CredentialFixtures.create(admin, Spec.of(ORG, null, SANDBOX, CREATED));
    }

    assertThat(insertCreatedBy(ofAccount.id())).isEqualTo("1 rows");
    assertThat(insertCreatedBy(ofOrganization.id())).isEqualTo("1 rows");
    long before = credentials();
    for (UUID refused : List.of(otherOrganization.id(), otherEnvironment.id(), UUID.randomUUID())) {
      assertThat(insertCreatedBy(refused)).isEqualTo("23503");
    }
    assertThat(credentials()).as("a recusa não deixa credencial").isEqualTo(before);
  }

  @Test
  void aRevokedCreatorIsStillReferenced() throws SQLException {
    assertThat(updateAsAdmin(ofAccount, "created_by = '" + ofOrganization.id() + "'"))
        .isEqualTo("1 rows");

    assertThat(updateAsApi(orgScope(), ofOrganization, "revoked_at = now()")).isEqualTo("1 rows");

    assertThat(creatorOf(ofAccount)).isEqualTo(ofOrganization.id().toString());
  }

  /** A credencial que o operador emite não tem quem a criou, e ele não pode dizer que tem. */
  @Test
  void theOperatorDoesNotWriteACreator() throws SQLException {
    UUID issued = UUID.randomUUID();
    String insert =
        "INSERT INTO public.api_credential (id, organization_id, environment, name, key_id,"
            + " secret_sha256, scopes, created_at%s) VALUES ('%s', '"
            + ORG
            + "', 'production', 'credential', replace(gen_random_uuid()::text, '-', ''),"
            + " sha256(gen_random_uuid()::text::bytea), ARRAY['envelopes:read'], now()%s)";
    String creator = ", '" + ofOrganization.id() + "'";

    assertThat(
            as("app_ops", orgScope(), insert.formatted(", created_by", UUID.randomUUID(), creator)))
        .isEqualTo(DENIED);
    assertThat(as("app_ops", orgScope(), insert.formatted("", issued, ""))).isEqualTo("1 rows");

    try (Connection admin = database.admin();
        Statement statement = admin.createStatement();
        ResultSet row =
            statement.executeQuery(
                "SELECT created_by FROM public.api_credential WHERE id = '" + issued + "'")) {
      assertThat(row.next()).isTrue();
      assertThat(row.getString(1)).isNull();
    }
  }

  private static long credentials() throws SQLException {
    try (Connection admin = database.admin();
        Statement statement = admin.createStatement();
        ResultSet row = statement.executeQuery("SELECT count(*) FROM public.api_credential")) {
      row.next();
      return row.getLong(1);
    }
  }

  /** O expurgo de quem criou solta a referência e não toca o resto da linha, nem a revogação. */
  @Test
  void deletingTheCreatorOnlyClearsTheReference() throws SQLException {
    Credential creator;
    Credential active;
    Credential revoked;
    try (Connection admin = database.admin();
        Statement statement = admin.createStatement()) {
      creator = CredentialFixtures.create(admin, Spec.of(ORG, ACCOUNT, PRODUCTION, CREATED));
      active = CredentialFixtures.create(admin, Spec.of(ORG, ACCOUNT, PRODUCTION, CREATED));
      revoked =
          CredentialFixtures.create(
              admin, Spec.of(ORG, ACCOUNT, PRODUCTION, CREATED).revokedAt(CREATED));
      for (Credential created : List.of(active, revoked)) {
        assertThat(updateAsAdmin(created, "created_by = '" + creator.id() + "'"))
            .isEqualTo("1 rows");
      }
      List<String> before = List.of(rest(active), rest(revoked));

      statement.execute("DELETE FROM public.api_credential WHERE id = '" + creator.id() + "'");

      assertThat(List.of(rest(active), rest(revoked))).isEqualTo(before);
      assertThat(creatorOf(active)).isNull();
      assertThat(creatorOf(revoked)).isNull();
    }
    assertThat(resolved(active)).isNotEmpty();
    assertThat(resolved(revoked)).isEmpty();
  }

  private static String insertCreatedBy(UUID creator) throws SQLException {
    return asApi(
        accountScope(),
        insert(ORG, ACCOUNT, PRODUCTION, "envelopes:read")
            .replace("created_at)", "created_at, created_by)")
            .replace("now())", "now(), '" + creator + "')"));
  }

  /** A linha inteira, sem quem criou. */
  private static String rest(Credential credential) throws SQLException {
    return String.valueOf(single("(to_jsonb(c) - 'created_by')::text", credential));
  }

  private static @Nullable String creatorOf(Credential credential) throws SQLException {
    return single("c.created_by::text", credential);
  }

  private static @Nullable String single(String expression, Credential credential)
      throws SQLException {
    try (Connection admin = database.admin();
        Statement statement = admin.createStatement();
        ResultSet row =
            statement.executeQuery(
                "SELECT "
                    + expression
                    + " FROM public.api_credential c WHERE c.id = '"
                    + credential.id()
                    + "'")) {
      assertThat(row.next()).isTrue();
      return row.getString(1);
    }
  }

  // Inserção

  @Test
  void theApiInsertsOnlyInItsOwnScope() throws SQLException {
    assertThat(insertAsApi(accountScope(), ORG, ACCOUNT, PRODUCTION, "envelopes:read"))
        .isEqualTo("1 rows");
    assertThat(insertAsApi(orgScope(), ORG, null, PRODUCTION, "accounts:manage"))
        .isEqualTo("1 rows");

    assertThat(insertAsApi(orgScope(), OTHER_ORG, null, PRODUCTION, "envelopes:read"))
        .isEqualTo(DENIED);
    assertThat(insertAsApi(orgScope(), ORG, null, SANDBOX, "envelopes:read")).isEqualTo(DENIED);
    assertThat(insertAsApi(accountScope(), ORG, null, PRODUCTION, "envelopes:read"))
        .isEqualTo(DENIED);
    assertThat(insertAsApi(accountScope(), ORG, SIBLING, PRODUCTION, "envelopes:read"))
        .isEqualTo(DENIED);
    assertThat(insertAsApi(orgScope(), ORG, OTHER_ACCOUNT, PRODUCTION, "envelopes:read"))
        .as("chave composta")
        .isEqualTo("23503");
    assertThat(insertAsApi(accountScope(), ORG, ACCOUNT, PRODUCTION, "accounts:manage"))
        .as("escopo de organização em credencial de conta")
        .isEqualTo("23514");
  }

  @Test
  void aCredentialIsNotInsertedRevokedNorUsed() throws SQLException {
    for (String column : List.of("revoked_at", "last_used_at")) {
      assertThat(
              asApi(
                  accountScope(),
                  insert(ORG, ACCOUNT, PRODUCTION, "envelopes:read")
                      .replace("created_at)", "created_at, " + column + ")")
                      .replace("now())", "now(), now())")))
          .as(column)
          .isEqualTo(DENIED);
    }
  }

  // Apoio

  private record Scope(
      String level, String environment, UUID organization, @Nullable UUID account) {}

  private static Scope accountScope() {
    return new Scope("account", PRODUCTION, ORG, ACCOUNT);
  }

  private static Scope orgScope() {
    return new Scope("org", PRODUCTION, ORG, null);
  }

  private static Scope ownScope(Credential credential) {
    return credential.accountId() == null ? orgScope() : accountScope();
  }

  private static String updateAsApi(Scope scope, Credential credential, String assignment)
      throws SQLException {
    return asApi(scope, update(credential, assignment));
  }

  private static String update(Credential credential, String assignment) {
    return "UPDATE public.api_credential SET "
        + assignment
        + " WHERE id = '"
        + credential.id()
        + "'";
  }

  private static String updateAsAdmin(Credential credential, String assignment)
      throws SQLException {
    try (Connection admin = database.admin()) {
      return outcome(admin, update(credential, assignment));
    }
  }

  private static String insertAsApi(
      Scope scope, UUID organization, @Nullable UUID account, String environment, String apiScope)
      throws SQLException {
    return asApi(scope, insert(organization, account, environment, apiScope));
  }

  private static String insert(
      UUID organization, @Nullable UUID account, String environment, String apiScope) {
    return "INSERT INTO public.api_credential (id, organization_id, account_id, environment, name,"
        + " key_id, secret_sha256, scopes, expires_at, created_at) VALUES (gen_random_uuid(), '"
        + organization
        + "', "
        + (account == null ? "NULL" : "'" + account + "'")
        + ", '"
        + environment
        + "', 'credential', replace(gen_random_uuid()::text, '-', ''),"
        + " sha256(gen_random_uuid()::text::bytea), ARRAY['"
        + apiScope
        + "'], NULL, now())";
  }

  /** Roda como app_api no escopo e confirma: as linhas alcançadas ou o SQLSTATE da recusa. */
  private static String asApi(Scope scope, String sql) throws SQLException {
    return as("app_api", scope, sql);
  }

  private static String as(String role, Scope scope, String sql) throws SQLException {
    try (Connection api = database.connectAs(role)) {
      api.setAutoCommit(false);
      EnvelopeFixtures.openContext(
          api, scope.level(), scope.environment(), scope.organization(), scope.account());
      String outcome = outcome(api, sql);
      if (outcome.endsWith("rows")) {
        api.commit();
      } else {
        api.rollback();
      }
      return outcome;
    }
  }

  private static String outcome(Connection connection, String sql) {
    try (Statement statement = connection.createStatement()) {
      return statement.executeUpdate(sql) + " rows";
    } catch (SQLException refused) {
      return String.valueOf(refused.getSQLState());
    }
  }

  /** O que a autenticação leria da credencial; vazio se ela não resolve. */
  private static List<String> resolved(Credential credential) throws SQLException {
    try (Connection api = database.connectAs("app_api");
        PreparedStatement statement =
            api.prepareStatement(
                "SELECT r.id || ' ' || r.organization_id || ' ' || coalesce(r.account_id::text, '-')"
                    + " || ' ' || r.environment || ' ' || encode(r.secret_sha256, 'hex')"
                    + " || ' ' || r.scopes::text || ' ' || coalesce(r.expires_at::text, '-')"
                    + " FROM public.resolve_credential(?) r")) {
      statement.setString(1, credential.keyId());
      try (ResultSet rows = statement.executeQuery()) {
        return rows.next() ? List.of(rows.getString(1)) : List.of();
      }
    }
  }
}
