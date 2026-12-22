package io.github.okeimind.audit;

import static io.github.okeimind.audit.AuditFixtures.PRODUCTION;
import static io.github.okeimind.audit.AuditFixtures.SANDBOX;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.audit.AuditFixtures.StoredEvent;
import io.github.okeimind.audit.AuditFixtures.Tenant;
import io.github.okeimind.audit.internal.EventHash;
import io.github.okeimind.audit.internal.HashedEvent;
import io.github.okeimind.db.MigratedPostgres;
import io.github.okeimind.tenancy.TenantScope;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * O tenant e o ambiente fazem parte do hash: o mesmo conteúdo em duas contas ou em dois ambientes
 * dá hashes diferentes, e um escopo inteiro movido para outra conta pelo administrador deixa de
 * recalcular. A prova do lado do verificador vem com ele.
 */
@Testcontainers
class AuditTenantBindingIT {

  private static final Map<String, Object> DATA = Map.of("document_count", 2L);

  @Container private static final PostgreSQLContainer POSTGRES = MigratedPostgres.newContainer();

  private static MigratedPostgres database;
  private static UUID organization;
  private static Tenant first;
  private static Tenant second;
  private static AuditActor operator;

  /** Credencial da primeira conta: age na própria conta, sem {@code on_behalf_of}. */
  private static AuditActor ownCredential;

  private static AuditApp app;

  @BeforeAll
  static void start() throws SQLException {
    database = MigratedPostgres.migrate(POSTGRES);
    organization = AuditFixtures.organization(database);
    first = AuditFixtures.account(database, organization, PRODUCTION);
    second = AuditFixtures.account(database, organization, PRODUCTION);
    operator = AuditActor.operator(UUID.randomUUID());
    ownCredential = AuditActor.credential(UUID.randomUUID(), first.accountId());
    app = AuditApp.start(POSTGRES, database, "app_api", 2, AuditApp.FreePayloadApplication.class);
  }

  @AfterAll
  static void stop() {
    if (app != null) {
      app.close();
    }
  }

  /**
   * A mesma organização em produção e no sandbox: mesmo escopo, mesmo tipo, mesmo instante, mesmo
   * ator e mesmos dados. Só o ambiente muda, e o hash também.
   */
  @Test
  void sameContentInTwoEnvironmentsHasDifferentHashes() throws SQLException {
    AuditScope scope = AuditScope.organization(organization);
    TenantScope production = TenantScope.org(PRODUCTION, organization);
    TenantScope sandbox = TenantScope.org(SANDBOX, organization);
    app.startChain(production, scope);
    app.startChain(sandbox, scope);

    AppendedEvent inProduction =
        app.append(production, operator, scope, "organization.updated", DATA);
    AppendedEvent inSandbox = app.append(sandbox, operator, scope, "organization.updated", DATA);

    assertThat(inProduction.seq()).isEqualTo(1);
    assertThat(inSandbox.seq()).isEqualTo(1);
    assertThat(inProduction.hash()).isNotEqualTo(inSandbox.hash());
    try (Connection admin = database.admin()) {
      StoredEvent a = AuditFixtures.events(admin, PRODUCTION, scope).getFirst();
      StoredEvent b = AuditFixtures.events(admin, SANDBOX, scope).getFirst();
      assertThat(a.hashed())
          .usingRecursiveComparison()
          .ignoringFields("environment")
          .isEqualTo(b.hashed());
      assertThat(a.recomputedHash()).isEqualTo(a.hash());
      assertThat(b.recomputedHash()).isEqualTo(b.hash());
    }
  }

  /** O evento gravado na primeira conta, recalculado com a segunda conta, dá outro hash. */
  @Test
  void sameContentInTwoAccountsHasDifferentHashes() throws SQLException {
    AuditScope scope = AuditScope.envelope(AuditFixtures.envelope(database, first));
    app.startChain(first.account(), scope);
    AppendedEvent event =
        app.append(first.account(), ownCredential, scope, "envelope.created", DATA);

    try (Connection admin = database.admin()) {
      HashedEvent stored = AuditFixtures.events(admin, PRODUCTION, scope).getFirst().hashed();
      assertThat(stored.onBehalfOf()).isNull();
      assertThat(EventHash.of(stored)).isEqualTo(event.hash());
      HashedEvent inSecond =
          new HashedEvent(
              stored.organizationId(),
              second.accountId(),
              stored.environment(),
              stored.scope(),
              stored.seq(),
              stored.prevHash(),
              stored.type(),
              stored.occurredAt(),
              stored.actorType(),
              stored.actorId(),
              stored.onBehalfOf(),
              stored.data());
      assertThat(EventHash.of(inSecond)).isNotEqualTo(event.hash());
    }
  }

  /**
   * O administrador move um escopo inteiro, eventos e cabeça, para outra conta da organização,
   * desligando os gatilhos. A cadeia continua encadeada, mas nenhum hash recalcula.
   */
  @Test
  void scopeMovedToAnotherAccountNoLongerRecalculates() throws SQLException {
    AuditScope scope = AuditScope.envelope(AuditFixtures.envelope(database, first));
    app.startChain(first.account(), scope);
    for (int i = 0; i < 3; i++) {
      app.append(
          first.account(), ownCredential, scope, "envelope.viewed", Map.of("view", (long) i));
    }
    try (Connection admin = database.admin()) {
      AuditAppendConcurrencyIT.assertChain(AuditFixtures.events(admin, PRODUCTION, scope), 3);
      admin.setAutoCommit(false);
      try (Statement statement = admin.createStatement()) {
        statement.execute("SET LOCAL session_replication_role = replica");
        statement.execute(
            "UPDATE public.audit_event SET account_id = '%s' WHERE scope_id = '%s'"
                .formatted(second.accountId(), scope.id()));
        statement.execute(
            "UPDATE public.audit_chain SET account_id = '%s' WHERE scope_id = '%s'"
                .formatted(second.accountId(), scope.id()));
      }
      admin.commit();
      admin.setAutoCommit(true);

      List<StoredEvent> moved = AuditFixtures.events(admin, PRODUCTION, scope);
      assertThat(moved).allSatisfy(e -> assertThat(e.onBehalfOf()).isNull());
      assertThat(moved)
          .hasSize(3)
          .allSatisfy(e -> assertThat(e.accountId()).isEqualTo(second.accountId()));
      for (int i = 1; i < moved.size(); i++) {
        assertThat(moved.get(i).prevHash()).isEqualTo(moved.get(i - 1).hash());
      }
      assertThat(moved).allSatisfy(e -> assertThat(e.recomputedHash()).isNotEqualTo(e.hash()));
    }
  }
}
