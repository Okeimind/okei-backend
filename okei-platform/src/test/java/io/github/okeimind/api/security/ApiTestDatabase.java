package io.github.okeimind.api.security;

import io.github.okeimind.api.HmacKeys;
import io.github.okeimind.api.paging.TestCursorKeys;
import io.github.okeimind.db.CredentialFixtures;
import io.github.okeimind.db.CredentialFixtures.Credential;
import io.github.okeimind.db.CredentialFixtures.Spec;
import io.github.okeimind.db.MigratedPostgres;
import io.github.okeimind.db.TenantFixtures;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * PostgreSQL dos testes da autenticação por chave, com as migrações reais, a tabela-isca {@code
 * rls_test.tenant_bait} e as organizações, contas e credenciais de {@link ApiFixtures}. Um só
 * contêiner para todos os testes da API na mesma JVM.
 *
 * <p>A aplicação conecta como {@code app_api}; o teste grava como administrador, que ignora a RLS.
 */
final class ApiTestDatabase {

  /** Chave do HMAC do cursor das aplicações de teste da API, gerada nesta execução. */
  static final String CURSOR_KEY = TestCursorKeys.generated();

  private static ApiTestDatabase instance;

  private final PostgreSQLContainer container;
  private final MigratedPostgres database;
  private final ApiFixtures fixtures;

  private ApiTestDatabase() throws SQLException, IOException {
    container = MigratedPostgres.newContainer();
    container.start();
    database = MigratedPostgres.migrate(container);
    try (Connection admin = database.admin();
        Statement statement = admin.createStatement()) {
      statement.execute(resource("/db/tenant_bait.sql"));
      statement.execute(resource("/db/paging_bait.sql"));
    }
    fixtures = ApiFixtures.create(this);
  }

  static synchronized ApiTestDatabase get() {
    if (instance == null) {
      try {
        instance = new ApiTestDatabase();
      } catch (SQLException | IOException error) {
        throw new IllegalStateException("API test database did not start", error);
      }
    }
    return instance;
  }

  /** Propriedades da aplicação de teste: banco como {@code app_api} e Tomcat de uma thread. */
  static void register(DynamicPropertyRegistry registry) {
    register(registry, 4, 1);
  }

  /** As mesmas propriedades, com o tamanho do pool do banco e o número de threads do Tomcat. */
  static void register(DynamicPropertyRegistry registry, int poolSize, int tomcatThreads) {
    ApiTestDatabase db = get();
    registry.add("spring.autoconfigure.exclude", () -> "");
    registry.add("spring.flyway.enabled", () -> "false");
    registry.add("spring.datasource.url", db.container::getJdbcUrl);
    registry.add("spring.datasource.username", () -> "app_api");
    registry.add("spring.datasource.password", () -> db.passwordOf("app_api"));
    registry.add("okei.database.migration-role", db::migrationRole);
    registry.add("spring.datasource.hikari.maximum-pool-size", () -> Integer.toString(poolSize));
    // Os contextos do Spring ficam vivos até o fim da suíte e dividem o mesmo PostgreSQL.
    registry.add("spring.datasource.hikari.minimum-idle", () -> "1");
    registry.add("okei.api.rate-limit.pool-minimum-idle", () -> "1");
    registry.add("server.tomcat.threads.max", () -> Integer.toString(tomcatThreads));
    registry.add("server.tomcat.threads.min-spare", () -> Integer.toString(tomcatThreads));
    registry.add(HmacKeys.CURSOR_KEY, () -> CURSOR_KEY);
  }

  ApiFixtures fixtures() {
    return fixtures;
  }

  /** O banco, para a ferramenta de operação conectar como {@code app_ops}. */
  MigratedPostgres database() {
    return database;
  }

  Connection admin() throws SQLException {
    return database.admin();
  }

  /**
   * Conexões do papel que não estão ociosas e cuja consulta, em curso ou presa numa transação
   * aberta, cita o texto dado.
   */
  int activeConnectionsOf(String role, String queryText) throws SQLException {
    try (Connection admin = admin();
        PreparedStatement statement =
            admin.prepareStatement(
                "SELECT count(*) FROM pg_stat_activity WHERE usename = ? AND state <> 'idle'"
                    + " AND position(? in query) > 0")) {
      statement.setString(1, role);
      statement.setString(2, queryText);
      try (ResultSet result = statement.executeQuery()) {
        result.next();
        return result.getInt(1);
      }
    }
  }

  /** O administrador que aplicou as migrações. */
  String migrationRole() {
    return container.getUsername();
  }

  /** URL JDBC do banco, para uma segunda aplicação de teste no mesmo contêiner. */
  String jdbcUrl() {
    return container.getJdbcUrl();
  }

  String passwordOf(String role) {
    try {
      return database.passwordOf(role);
    } catch (SQLException error) {
      throw new IllegalStateException(error);
    }
  }

  void createOrganization(UUID id, Instant createdAt) throws SQLException {
    try (Connection admin = admin()) {
      TenantFixtures.createOrganization(admin, id, "Organização de teste", createdAt);
    }
  }

  void createAccount(UUID id, UUID organization, String environment, Instant createdAt)
      throws SQLException {
    try (Connection admin = admin()) {
      TenantFixtures.createAccount(admin, id, organization, environment, "Conta", createdAt);
    }
  }

  Credential createCredential(Spec spec) throws SQLException {
    try (Connection admin = admin()) {
      return CredentialFixtures.create(admin, spec);
    }
  }

  /**
   * Grava uma credencial de conta com o escopo {@code accounts:manage}, que o {@code CHECK} da
   * tabela recusa: o administrador tira a restrição, grava a linha e a devolve sem validar as
   * linhas existentes.
   */
  Credential createForbiddenAccountCredential(Spec spec) throws SQLException {
    try (Connection admin = admin();
        Statement statement = admin.createStatement()) {
      admin.setAutoCommit(false);
      statement.execute(
          "ALTER TABLE public.api_credential DROP CONSTRAINT api_credential_account_scope_check");
      Credential credential = CredentialFixtures.create(admin, spec);
      statement.execute(
          "ALTER TABLE public.api_credential ADD CONSTRAINT api_credential_account_scope_check"
              + " CHECK (account_id IS NULL OR NOT ('accounts:manage' = ANY (scopes))) NOT VALID");
      admin.commit();
      return credential;
    }
  }

  void insertBait(UUID organization, UUID account, String environment, String label)
      throws SQLException {
    try (Connection admin = admin();
        PreparedStatement statement =
            admin.prepareStatement(
                "INSERT INTO rls_test.tenant_bait"
                    + " (id, organization_id, account_id, environment, label)"
                    + " VALUES (?, ?, ?, ?, ?)")) {
      statement.setObject(1, UUID.randomUUID());
      statement.setObject(2, organization);
      statement.setObject(3, account);
      statement.setString(4, environment);
      statement.setString(5, label);
      statement.executeUpdate();
    }
  }

  /** Linha da isca paginada, gravada como administrador. Devolve o id. */
  UUID insertPagedBait(
      UUID organization, UUID account, String environment, Instant createdAt, String label)
      throws SQLException {
    UUID id = UUID.randomUUID();
    try (Connection admin = admin();
        PreparedStatement statement =
            admin.prepareStatement(
                "INSERT INTO paging_test.tenant_page_bait"
                    + " (id, organization_id, account_id, environment, created_at, label)"
                    + " VALUES (?, ?, ?, ?, ?, ?)")) {
      statement.setObject(1, id);
      statement.setObject(2, organization);
      statement.setObject(3, account);
      statement.setString(4, environment);
      statement.setObject(
          5, java.time.OffsetDateTime.ofInstant(createdAt, java.time.ZoneOffset.UTC));
      statement.setString(6, label);
      statement.executeUpdate();
    }
    return id;
  }

  void setOrganizationStatus(UUID organization, String status) throws SQLException {
    update("UPDATE public.organization SET status = ? WHERE id = ?", status, organization);
  }

  void setAccountStatus(UUID account, String status) throws SQLException {
    update("UPDATE public.account SET status = ? WHERE id = ?", status, account);
  }

  void revoke(UUID credential, Instant at) throws SQLException {
    update(
        "UPDATE public.api_credential SET revoked_at = ? WHERE id = ?",
        Timestamp.from(at),
        credential);
  }

  /** Rótulos da isca gravados como administrador, sem RLS. */
  List<String> baitLabels(UUID account) throws SQLException {
    try (Connection admin = admin();
        PreparedStatement statement =
            admin.prepareStatement(
                "SELECT label FROM rls_test.tenant_bait WHERE account_id = ? ORDER BY label")) {
      statement.setObject(1, account);
      try (var rows = statement.executeQuery()) {
        List<String> labels = new java.util.ArrayList<>();
        while (rows.next()) {
          labels.add(rows.getString(1));
        }
        return labels;
      }
    }
  }

  /** Apaga o estado de todos os baldes do limite: cada teste começa com os baldes cheios. */
  void clearRateLimitBuckets() {
    try (Connection admin = admin();
        Statement statement = admin.createStatement()) {
      statement.executeUpdate("DELETE FROM public.rate_limit_bucket");
    } catch (SQLException error) {
      throw new IllegalStateException("rate limit buckets were not cleared", error);
    }
  }

  /** As chaves dos baldes que estão na tabela. */
  List<byte[]> rateLimitBucketKeys() {
    try (Connection admin = admin();
        Statement statement = admin.createStatement();
        ResultSet rows = statement.executeQuery("SELECT key_hmac FROM public.rate_limit_bucket")) {
      List<byte[]> keys = new ArrayList<>();
      while (rows.next()) {
        keys.add(rows.getBytes(1));
      }
      return keys;
    } catch (SQLException error) {
      throw new IllegalStateException("rate limit buckets were not read", error);
    }
  }

  private void update(String sql, Object... values) throws SQLException {
    try (Connection admin = admin();
        PreparedStatement statement = admin.prepareStatement(sql)) {
      for (int i = 0; i < values.length; i++) {
        statement.setObject(i + 1, values[i]);
      }
      if (statement.executeUpdate() != 1) {
        throw new IllegalStateException("expected one row");
      }
    }
  }

  private static String resource(String path) throws IOException {
    try (InputStream in = ApiTestDatabase.class.getResourceAsStream(path)) {
      if (in == null) {
        throw new IOException("Recurso de teste ausente: " + path);
      }
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
  }
}
