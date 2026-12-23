package io.github.okeimind.audit;

import static io.github.okeimind.audit.AuditFixtures.PRODUCTION;
import static io.github.okeimind.audit.AuditFixtures.SANDBOX;
import static io.github.okeimind.audit.AuditFixtures.exec;
import static io.github.okeimind.audit.AuditFixtures.failureOf;
import static io.github.okeimind.audit.AuditFixtures.insertEvent;
import static io.github.okeimind.audit.AuditFixtures.someHash;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.audit.AuditFixtures.StoredEvent;
import io.github.okeimind.audit.AuditFixtures.Tenant;
import io.github.okeimind.db.MigratedPostgres;
import io.github.okeimind.tenancy.TenantScope;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Cadeia da organização, uma por organização e ambiente, com {@code account_id} nulo. A política de
 * tenant não muda: a linha aparece só no escopo {@code org} da própria organização e do mesmo
 * ambiente. Os ataques rodam pelo {@code app_api} com SQL direto.
 */
@Testcontainers
class AuditOrganizationScopeIT {

  private static final String CHECK_VIOLATION = "23514";
  private static final String NOT_CHAINED = "AT003";
  private static final String INSUFFICIENT_PRIVILEGE = "42501";
  private static final String HEAD =
      "INSERT INTO public.audit_chain (environment, scope_type, scope_id, organization_id,"
          + " account_id) VALUES (?, ?, ?, ?, ?)";

  @Container private static final PostgreSQLContainer POSTGRES = MigratedPostgres.newContainer();

  private static MigratedPostgres database;
  private static UUID organization;
  private static UUID otherOrganization;
  private static Tenant account;
  private static Tenant sandboxAccount;
  private static AuditActor operator;
  private static AuditApp app;

  @BeforeAll
  static void start() throws SQLException {
    database = MigratedPostgres.migrate(POSTGRES);
    organization = AuditFixtures.organization(database);
    otherOrganization = AuditFixtures.organization(database);
    account = AuditFixtures.account(database, organization, PRODUCTION);
    sandboxAccount = AuditFixtures.account(database, organization, SANDBOX);
    operator = AuditActor.operator(UUID.randomUUID());
    app = AuditApp.start(POSTGRES, database, "app_api", 2, AuditApp.FreePayloadApplication.class);
    for (String environment : List.of(PRODUCTION, SANDBOX)) {
      app.startChain(
          TenantScope.org(environment, organization), AuditScope.organization(organization));
    }
    app.startChain(
        TenantScope.org(PRODUCTION, otherOrganization), AuditScope.organization(otherOrganization));
  }

  @AfterAll
  static void stop() {
    if (app != null) {
      app.close();
    }
  }

  private static TenantScope org(String environment) {
    return TenantScope.org(environment, organization);
  }

  private static AppendedEvent appendInOrg(String environment, UUID org) {
    return app.append(
        TenantScope.org(environment, org),
        operator,
        AuditScope.organization(org),
        "organization.updated",
        Map.of("field", "status"));
  }

  @Test
  void organizationChainHasNoAccountAndItsOwnSequencePerEnvironment() throws SQLException {
    AppendedEvent production = appendInOrg(PRODUCTION, organization);
    AppendedEvent sandbox = appendInOrg(SANDBOX, organization);
    AppendedEvent other = appendInOrg(PRODUCTION, otherOrganization);

    assertThat(production.environment()).isEqualTo(PRODUCTION);
    assertThat(sandbox.environment()).isEqualTo(SANDBOX);
    assertThat(production.scope()).isEqualTo(AuditScope.organization(organization));
    assertThat(other.scope()).isEqualTo(AuditScope.organization(otherOrganization));
    try (Connection admin = database.admin()) {
      for (String environment : List.of(PRODUCTION, SANDBOX)) {
        List<StoredEvent> events =
            AuditFixtures.events(admin, environment, AuditScope.organization(organization));
        assertThat(events).isNotEmpty();
        assertThat(events.getFirst().seq()).isEqualTo(1);
        assertThat(events)
            .allSatisfy(e -> {
              assertThat(e.accountId()).isNull();
              assertThat(e.onBehalfOf()).isNull();
              assertThat(e.organizationId()).isEqualTo(organization);
              assertThat(e.scope().id()).isEqualTo(organization);
            });
        AuditAppendConcurrencyIT.assertChain(events, events.size());
      }
      assertThat(
              AuditFixtures.events(admin, PRODUCTION, AuditScope.organization(otherOrganization))
                  .getFirst()
                  .seq())
          .isEqualTo(1);
    }
    assertThat(production.hash()).isNotEqualTo(sandbox.hash()).isNotEqualTo(other.hash());
  }

  @Test
  void organizationRowsAreVisibleOnlyInTheOrgScopeOfTheSameOrganizationAndEnvironment()
      throws SQLException {
    appendInOrg(PRODUCTION, organization);
    String rows =
        "SELECT count(*) FROM public.audit_event WHERE scope_type = 'organization'"
            + " AND scope_id = '"
            + organization
            + "'";
    String heads =
        "SELECT count(*) FROM public.audit_chain WHERE scope_type = 'organization'"
            + " AND scope_id = '"
            + organization
            + "'";

    assertThat(visible(org(PRODUCTION), rows)).isPositive();
    assertThat(visible(org(PRODUCTION), heads)).isEqualTo(1);
    for (TenantScope blind :
        List.of(
            account.account(),
            sandboxAccount.account(),
            TenantScope.org(PRODUCTION, otherOrganization))) {
      assertThat(visible(blind, rows)).isZero();
      assertThat(visible(blind, heads)).isZero();
    }
    // O sandbox enxerga só a cadeia dele.
    assertThat(visible(org(SANDBOX), heads)).isEqualTo(1);
    try (Connection admin = database.admin()) {
      List<StoredEvent> production =
          AuditFixtures.events(admin, PRODUCTION, AuditScope.organization(organization));
      long sandboxBefore =
          AuditFixtures.events(admin, SANDBOX, AuditScope.organization(organization)).size();
      appendInOrg(SANDBOX, organization);
      assertThat(AuditFixtures.events(admin, PRODUCTION, AuditScope.organization(organization)))
          .hasSize(production.size());
      assertThat(AuditFixtures.events(admin, SANDBOX, AuditScope.organization(organization)))
          .hasSize((int) sandboxBefore + 1);
    }
  }

  @Test
  void appendOutsideTheOrgScopeOfTheOrganizationDoesNotFindTheHead() {
    for (TenantScope blind :
        List.of(account.account(), TenantScope.org(PRODUCTION, otherOrganization))) {
      assertThatThrownBy(() ->
              app.append(
                  blind,
                  operator,
                  AuditScope.organization(organization),
                  "organization.updated",
                  Map.of()))
          .isInstanceOfSatisfying(
              AuditRejectedException.class,
              e -> assertThat(e.reason()).isEqualTo(AuditRejectedException.Reason.CHAIN_NOT_FOUND));
    }
    // A cabeça da organização no escopo de uma conta não é criada.
    assertThatThrownBy(
            () -> app.startChain(account.account(), AuditScope.organization(organization)))
        .isInstanceOfSatisfying(
            AuditRejectedException.class,
            e -> assertThat(e.reason()).isEqualTo(AuditRejectedException.Reason.SCOPE_MISMATCH));
  }

  @Test
  void organizationHeadWithAnAccountIsRefusedByTheCheck() throws SQLException {
    assertThat(
            headAttempt(
                org(PRODUCTION), PRODUCTION, "organization", organization, account.accountId()))
        .isEqualTo(CHECK_VIOLATION);
  }

  @Test
  void accountOrEnvelopeHeadWithoutAnAccountIsRefusedByTheCheck() throws SQLException {
    assertThat(headAttempt(org(PRODUCTION), PRODUCTION, "envelope", UUID.randomUUID(), null))
        .isEqualTo(CHECK_VIOLATION);
    assertThat(headAttempt(org(PRODUCTION), PRODUCTION, "account", account.accountId(), null))
        .isEqualTo(CHECK_VIOLATION);
    // No escopo de uma conta, o WITH CHECK recusa antes.
    assertThat(headAttempt(account.account(), PRODUCTION, "envelope", UUID.randomUUID(), null))
        .isEqualTo(INSUFFICIENT_PRIVILEGE);
  }

  @Test
  void organizationHeadWithAnotherScopeIdIsRefusedByTheCheck() throws SQLException {
    assertThat(headAttempt(org(PRODUCTION), PRODUCTION, "organization", otherOrganization, null))
        .isEqualTo(CHECK_VIOLATION);
    assertThat(headAttempt(org(PRODUCTION), PRODUCTION, "organization", UUID.randomUUID(), null))
        .isEqualTo(CHECK_VIOLATION);
  }

  /**
   * O evento de organização com conta, ou de conta sem conta, para primeiro no gatilho de
   * encadeamento; sem ele, o CHECK recusa.
   */
  @Test
  void eventWithTheWrongAccountForItsScopeIsRefused() throws SQLException {
    AuditScope scope = AuditScope.organization(organization);
    String last = lastHash(PRODUCTION, scope);
    long next = nextSeq(PRODUCTION, scope);

    assertThat(
            failureOf(
                database,
                "app_api",
                org(PRODUCTION),
                false,
                c ->
                    insertEvent(
                        c,
                        PRODUCTION,
                        scope,
                        next,
                        organization,
                        account.accountId(),
                        last,
                        someHash())))
        .isEqualTo(NOT_CHAINED);
    assertThat(
            failureOf(
                database,
                "admin",
                null,
                false,
                c -> {
                  exec(c, "ALTER TABLE public.audit_event DISABLE TRIGGER audit_event_chains");
                  insertEvent(
                      c,
                      PRODUCTION,
                      scope,
                      next,
                      organization,
                      account.accountId(),
                      last,
                      someHash());
                }))
        .isEqualTo(CHECK_VIOLATION);
    AuditScope envelope = AuditScope.envelope(UUID.randomUUID());
    assertThat(
            failureOf(
                database,
                "admin",
                null,
                false,
                c -> {
                  exec(c, "ALTER TABLE public.audit_event DISABLE TRIGGER audit_event_chains");
                  insertEvent(c, PRODUCTION, envelope, 1, organization, null, null, someHash());
                }))
        .isEqualTo(CHECK_VIOLATION);
  }

  /**
   * Evento com o ambiente do sandbox no contexto de produção, com o seq e o hash anterior que
   * encadeariam na cadeia do sandbox: recusado, e a cabeça do sandbox não avança.
   */
  @Test
  void eventOfTheOtherEnvironmentIsRefusedAndItsHeadDoesNotMove() throws SQLException {
    AuditScope scope = AuditScope.organization(organization);
    appendInOrg(SANDBOX, organization);
    List<String> sandboxHead;
    try (Connection admin = database.admin()) {
      sandboxHead = AuditFixtures.head(admin, SANDBOX, scope);
    }
    long next = Long.parseLong(sandboxHead.get(0)) + 1;
    String hash = someHash();

    String attack =
        failureOf(
            database,
            "app_api",
            org(PRODUCTION),
            false,
            c -> {
              insertEvent(c, SANDBOX, scope, next, organization, null, sandboxHead.get(1), hash);
              exec(
                  c,
                  "UPDATE public.audit_chain SET last_seq = ?, last_hash = ?"
                      + " WHERE environment = 'sandbox' AND scope_type = 'organization'"
                      + " AND scope_id = ?",
                  next,
                  hash,
                  organization);
            });
    assertThat(attack).isEqualTo(NOT_CHAINED);
    // Só a cabeça, sem o evento: no contexto de produção a cabeça do sandbox nem aparece.
    assertThat(
            failureOf(
                database,
                "app_api",
                org(PRODUCTION),
                false,
                c ->
                    assertThat(
                            exec(
                                c,
                                "UPDATE public.audit_chain SET last_seq = last_seq + 1"
                                    + " WHERE environment = 'sandbox' AND scope_id = ?",
                                organization))
                        .isZero()))
        .isNull();
    try (Connection admin = database.admin()) {
      assertThat(AuditFixtures.head(admin, SANDBOX, scope)).isEqualTo(sandboxHead);
    }
  }

  private static long visible(TenantScope context, String sql) throws SQLException {
    try (Connection connection = database.connectAs("app_api")) {
      connection.setAutoCommit(false);
      try {
        AuditFixtures.openContext(connection, context);
        return AuditFixtures.count(connection, sql);
      } finally {
        connection.rollback();
      }
    }
  }

  private static @Nullable String headAttempt(
      TenantScope context, String environment, String type, UUID scopeId, @Nullable UUID accountId)
      throws SQLException {
    return failureOf(
        database,
        "app_api",
        context,
        false,
        c -> exec(c, HEAD, environment, type, scopeId, organization, accountId));
  }

  private static String lastHash(String environment, AuditScope scope) throws SQLException {
    try (Connection admin = database.admin()) {
      List<String> head = AuditFixtures.head(admin, environment, scope);
      if (head.get(0).equals("0")) {
        appendInOrg(environment, scope.id());
        head = AuditFixtures.head(admin, environment, scope);
      }
      return head.get(1);
    }
  }

  private static long nextSeq(String environment, AuditScope scope) throws SQLException {
    try (Connection admin = database.admin()) {
      return Long.parseLong(AuditFixtures.head(admin, environment, scope).get(0)) + 1;
    }
  }
}
