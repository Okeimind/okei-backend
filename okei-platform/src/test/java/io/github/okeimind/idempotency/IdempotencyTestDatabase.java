package io.github.okeimind.idempotency;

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
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * PostgreSQL dos testes de idempotência, com as migrações reais, as tabelas de teste de {@code
 * idempotency_widget.sql} e as organizações, contas e credenciais abaixo. Um só contêiner para os
 * testes de idempotência na mesma JVM. A aplicação conecta como {@code app_api}; o teste lê e grava
 * como administrador, que ignora a RLS.
 *
 * <ul>
 *   <li>Organização X: contas irmãs X1 e X2 em produção e X3 no sandbox; credencial de cada conta,
 *       uma só de leitura em X1 e credencial da organização nos dois ambientes.
 *   <li>Organização Y: conta Y1 e a credencial dela.
 * </ul>
 */
final class IdempotencyTestDatabase {

  static final String PRODUCTION = "production";
  static final String SANDBOX = "sandbox";

  /** Instante inicial do relógio das aplicações de teste. */
  static final Instant START = Instant.parse("2026-06-01T09:00:00Z");

  private static final Instant CREATED = START.minusSeconds(86_400);
  private static final List<String> WRITE = List.of("envelopes:read", "envelopes:write");

  private static IdempotencyTestDatabase instance;

  private final PostgreSQLContainer container;
  private final MigratedPostgres database;

  final UUID orgX = UUID.randomUUID();
  final UUID orgY = UUID.randomUUID();
  final UUID x1 = UUID.randomUUID();
  final UUID x2 = UUID.randomUUID();
  final UUID x3Sandbox = UUID.randomUUID();
  final UUID y1 = UUID.randomUUID();

  final Credential x1Key;
  final Credential x1ReadOnly;
  final Credential x2Key;
  final Credential x3SandboxKey;
  final Credential xOrgKey;
  final Credential xOrgSandboxKey;
  final Credential y1Key;

  private IdempotencyTestDatabase() throws SQLException, IOException {
    container = MigratedPostgres.newContainer();
    container.start();
    database = MigratedPostgres.migrate(container);
    try (Connection admin = database.admin();
        Statement statement = admin.createStatement()) {
      statement.execute(resource("/db/idempotency_widget.sql"));
      TenantFixtures.createOrganization(admin, orgX, "Organização X", CREATED);
      TenantFixtures.createOrganization(admin, orgY, "Organização Y", CREATED);
      TenantFixtures.createAccount(admin, x1, orgX, PRODUCTION, "X1", CREATED);
      TenantFixtures.createAccount(admin, x2, orgX, PRODUCTION, "X2", CREATED);
      TenantFixtures.createAccount(admin, x3Sandbox, orgX, SANDBOX, "X3", CREATED);
      TenantFixtures.createAccount(admin, y1, orgY, PRODUCTION, "Y1", CREATED);
      x1Key = CredentialFixtures.create(admin, account(orgX, x1, PRODUCTION));
      x1ReadOnly =
          CredentialFixtures.create(
              admin, account(orgX, x1, PRODUCTION).withScopes(List.of("envelopes:read")));
      x2Key = CredentialFixtures.create(admin, account(orgX, x2, PRODUCTION));
      x3SandboxKey = CredentialFixtures.create(admin, account(orgX, x3Sandbox, SANDBOX));
      xOrgKey = CredentialFixtures.create(admin, organization(orgX, PRODUCTION));
      xOrgSandboxKey = CredentialFixtures.create(admin, organization(orgX, SANDBOX));
      y1Key = CredentialFixtures.create(admin, account(orgY, y1, PRODUCTION));
    }
  }

  static synchronized IdempotencyTestDatabase get() {
    if (instance == null) {
      try {
        instance = new IdempotencyTestDatabase();
      } catch (SQLException | IOException error) {
        throw new IllegalStateException("idempotency test database did not start", error);
      }
    }
    return instance;
  }

  /** Banco como {@code app_api}, com o pool e as threads do Tomcat pedidos. */
  static void register(DynamicPropertyRegistry registry, int poolSize, int tomcatThreads) {
    IdempotencyTestDatabase db = get();
    registry.add("spring.autoconfigure.exclude", () -> "");
    registry.add("spring.flyway.enabled", () -> "false");
    registry.add("spring.datasource.url", db.container::getJdbcUrl);
    registry.add("spring.datasource.username", () -> "app_api");
    registry.add("spring.datasource.password", () -> db.passwordOf("app_api"));
    registry.add("spring.datasource.hikari.maximum-pool-size", () -> Integer.toString(poolSize));
    registry.add("spring.datasource.hikari.minimum-idle", () -> "1");
    registry.add("server.tomcat.threads.max", () -> Integer.toString(tomcatThreads));
    registry.add("server.tomcat.threads.min-spare", () -> "1");
    // Tempo máximo do limitador folgado: o teste de banco não depende da carga da máquina. A
    // falha aberta pelo tempo máximo tem teste próprio, com o tempo curto.
    registry.add("okei.api.rate-limit.store-timeout", () -> "5s");
  }

  static Spec account(UUID organization, UUID account, String environment) {
    return Spec.of(organization, account, environment, CREATED).withScopes(WRITE);
  }

  static Spec organization(UUID organization, String environment) {
    return Spec.of(organization, null, environment, CREATED)
        .withScopes(List.of("accounts:manage", "envelopes:read", "envelopes:write"));
  }

  static String bearer(Credential credential) {
    return "Bearer " + credential.key();
  }

  MigratedPostgres database() {
    return database;
  }

  Connection admin() throws SQLException {
    return database.admin();
  }

  Connection connectAs(String role) throws SQLException {
    return database.connectAs(role);
  }

  private String passwordOf(String role) {
    try {
      return database.passwordOf(role);
    } catch (SQLException error) {
      throw new IllegalStateException(error);
    }
  }

  /** Linhas de uma consulta como administrador, uma coluna em texto. */
  List<String> strings(String sql, Object... values) {
    try (Connection admin = admin();
        PreparedStatement statement = admin.prepareStatement(sql)) {
      for (int i = 0; i < values.length; i++) {
        statement.setObject(i + 1, values[i]);
      }
      List<String> rows = new ArrayList<>();
      try (ResultSet result = statement.executeQuery()) {
        while (result.next()) {
          rows.add(result.getString(1));
        }
      }
      return rows;
    } catch (SQLException error) {
      throw new IllegalStateException(error);
    }
  }

  int update(String sql, Object... values) {
    try (Connection admin = admin();
        PreparedStatement statement = admin.prepareStatement(sql)) {
      for (int i = 0; i < values.length; i++) {
        statement.setObject(i + 1, values[i]);
      }
      return statement.executeUpdate();
    } catch (SQLException error) {
      throw new IllegalStateException(error);
    }
  }

  /** Widgets de uma conta, em ordem de criação. */
  List<String> widgetIds(UUID account) {
    return strings(
        "SELECT id::text FROM idem_test.widget WHERE account_id = ? ORDER BY created_at, id",
        account);
  }

  /** Widgets com o rótulo. */
  List<String> widgetsLabeled(String label) {
    return strings("SELECT id::text FROM idem_test.widget WHERE label = ? ORDER BY id", label);
  }

  int recordCount() {
    return Integer.parseInt(strings("SELECT count(*) FROM public.idempotency_record").getFirst());
  }

  /** Registros que apontam para o recurso. */
  List<String> recordsOf(@Nullable String resourceId) {
    return strings(
        "SELECT owner_type || ' ' || owner_id || ' ' || coalesce(account_id::text, '-') || ' '"
            + " || environment || ' ' || status_http FROM public.idempotency_record"
            + " WHERE resource_id::text = ?",
        resourceId);
  }

  /** Travas consultivas presentes no servidor inteiro. */
  List<String> advisoryLocks() {
    return strings(
        "SELECT pid || ' ' || objid || ' ' || granted FROM pg_catalog.pg_locks"
            + " WHERE locktype = 'advisory'");
  }

  void clearRecordsAndWidgets() {
    update("DELETE FROM public.idempotency_record");
    update("DELETE FROM idem_test.commit_bomb");
    update("DELETE FROM idem_test.widget");
    clearRateLimitBuckets();
  }

  /** Apaga o estado de todos os baldes do limite: os baldes voltam cheios. */
  void clearRateLimitBuckets() {
    update("DELETE FROM public.rate_limit_bucket");
  }

  private static String resource(String path) throws IOException {
    try (InputStream in = IdempotencyTestDatabase.class.getResourceAsStream(path)) {
      if (in == null) {
        throw new IOException("Recurso de teste ausente: " + path);
      }
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
  }
}
