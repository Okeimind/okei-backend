package io.github.okeimind.audit;

import static io.github.okeimind.audit.AuditFixtures.PRODUCTION;
import static io.github.okeimind.audit.AuditFixtures.exec;
import static io.github.okeimind.audit.AuditFixtures.failureOf;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.audit.AuditFixtures.StoredEvent;
import io.github.okeimind.audit.AuditFixtures.Tenant;
import io.github.okeimind.audit.AuditRejectedException.Reason;
import io.github.okeimind.db.MigratedPostgres;
import io.github.okeimind.tenancy.TenantScope;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Ator real do evento, {@code on_behalf_of} calculado, RLS das tabelas da trilha e o {@code append}
 * fora de transação. Os ataques ao banco rodam pelo papel de runtime real com SQL direto.
 */
@Testcontainers
class AuditActorIT {

  @Container private static final PostgreSQLContainer POSTGRES = MigratedPostgres.newContainer();

  private static MigratedPostgres database;
  private static Tenant tenant;
  private static Tenant sibling;
  private static Tenant stranger;
  private static AuditScope envelope;
  private static AuditApp app;
  private static AuditApp single;

  @BeforeAll
  static void start() throws SQLException {
    database = MigratedPostgres.migrate(POSTGRES);
    UUID organization = AuditFixtures.organization(database);
    tenant = AuditFixtures.account(database, organization, PRODUCTION);
    sibling = AuditFixtures.account(database, organization, PRODUCTION);
    stranger = AuditFixtures.account(database, AuditFixtures.organization(database), PRODUCTION);
    app = AuditApp.start(POSTGRES, database, "app_api", 2, ActorApplication.class);
    single = AuditApp.start(POSTGRES, database, "app_api", 1, ActorApplication.class);
    envelope = AuditScope.envelope(AuditFixtures.envelope(database, tenant));
    app.startChain(tenant.account(), envelope);
    app.append(
        tenant.account(),
        AuditActor.credential(UUID.randomUUID(), tenant.accountId()),
        envelope,
        "envelope.created",
        Map.of());
  }

  @AfterAll
  static void stop() {
    for (AuditApp started : new AuditApp[] {app, single}) {
      if (started != null) {
        started.close();
      }
    }
  }

  /** Aplicação com um serviço que chama o append com {@code SUPPORTS}. */
  @EnableAutoConfiguration
  static class ActorApplication {

    @Bean
    SupportsCaller supportsCaller(AuditTrail trail) {
      return new SupportsCaller(trail);
    }
  }

  /** Serviço com {@code SUPPORTS}: sem transação em curso, roda sem transação. */
  public static class SupportsCaller {

    private final AuditTrail trail;

    public SupportsCaller(AuditTrail trail) {
      this.trail = trail;
    }

    @Transactional(propagation = Propagation.SUPPORTS)
    public AppendedEvent record(AuditScope scope) {
      return trail.append(scope, "envelope.viewed", Map.of());
    }

    @Transactional(propagation = Propagation.SUPPORTS)
    public void start(AuditScope scope) {
      trail.startChain(scope);
    }
  }

  private static List<StoredEvent> events(AuditScope scope) throws SQLException {
    try (Connection admin = database.admin()) {
      return AuditFixtures.events(admin, PRODUCTION, scope);
    }
  }

  /** Última consulta da única conexão do pool, vista pelo administrador. */
  private static String lastQueryOfTheSinglePool() throws SQLException {
    try (Connection admin = database.admin();
        var statement =
            admin.prepareStatement(
                "SELECT query FROM pg_stat_activity WHERE usename = 'app_api'"
                    + " AND query LIKE 'SELECT ''marker-%'")) {
      try (var result = statement.executeQuery()) {
        return result.next() ? result.getString(1) : "";
      }
    }
  }

  // Ator

  @Test
  void appendWithoutActorFailsBeforeAnySqlAndWritesNothing() throws SQLException {
    int before = events(envelope).size();
    String marker = "marker-" + UUID.randomUUID();

    assertThatThrownBy(() ->
            single
                .tenants()
                .run(
                    tenant.account(),
                    status -> {
                      single.jdbc().queryForObject("SELECT '" + marker + "'", String.class);
                      try {
                        single.trail().append(envelope, "envelope.viewed", Map.of());
                      } finally {
                        assertThat(uncheckedLastQuery()).contains(marker);
                      }
                    }))
        .isInstanceOfSatisfying(
            AuditRejectedException.class, e -> assertThat(e.reason()).isEqualTo(Reason.NO_ACTOR));
    assertThat(events(envelope)).hasSize(before);
  }

  /** O caractere nulo, que o {@code jsonb} recusa, é evento inválido antes de qualquer SQL. */
  @Test
  void dataWithANulCharacterIsAnInvalidEventBeforeAnySql() throws SQLException {
    AuditActor actor = AuditActor.operator(UUID.randomUUID());
    int before = events(envelope).size();
    List<Map<String, ?>> invalid =
        List.of(
            Map.of("note", "a\u0000b"),
            Map.of("key\u0000", "value"),
            Map.of("nested", List.of(Map.of("deep", "\u0000"))));

    for (Map<String, ?> data : invalid) {
      String marker = "marker-" + UUID.randomUUID();
      assertThatThrownBy(() ->
              single
                  .tenants()
                  .run(
                      tenant.account(),
                      status -> {
                        single.jdbc().queryForObject("SELECT '" + marker + "'", String.class);
                        try {
                          ActorContext.call(
                              actor,
                              () -> single.trail().append(envelope, "envelope.viewed", data));
                        } finally {
                          assertThat(uncheckedLastQuery()).contains(marker);
                        }
                      }))
          .isInstanceOfSatisfying(
              AuditRejectedException.class,
              e -> assertThat(e.reason()).isEqualTo(Reason.INVALID_EVENT));
    }
    assertThat(events(envelope)).hasSize(before);
  }

  @Test
  void actorComesFromTheContextAndIsRecorded() throws SQLException {
    UUID credential = UUID.randomUUID();
    AppendedEvent event =
        app.append(
            tenant.account(),
            AuditActor.credential(credential, tenant.accountId()),
            envelope,
            "envelope.viewed",
            Map.of());

    StoredEvent stored = events(envelope).get((int) event.seq() - 1);
    assertThat(stored.actorType()).isEqualTo(ActorType.CREDENTIAL);
    assertThat(stored.actorId()).isEqualTo(credential.toString());
    assertThat(stored.onBehalfOf()).isNull();
    assertThat(stored.recomputedHash()).isEqualTo(stored.hash());
  }

  @Test
  void platformIsAcceptedOnlyInAutomaticEventTypes() throws SQLException {
    AuditActor platform = AuditActor.platform("expiration-job");
    AppendedEvent expired =
        app.append(tenant.account(), platform, envelope, "envelope.expired", Map.of());
    StoredEvent stored = events(envelope).get((int) expired.seq() - 1);
    assertThat(stored.actorType()).isEqualTo(ActorType.PLATFORM);
    assertThat(stored.actorId()).isEqualTo("expiration-job");
    assertThat(stored.onBehalfOf()).isNull();

    int before = events(envelope).size();
    for (String type : List.of("envelope.created", "signer.signed", "credential.revoked")) {
      assertThatThrownBy(() -> app.append(tenant.account(), platform, envelope, type, Map.of()))
          .as(type)
          .isInstanceOfSatisfying(
              AuditRejectedException.class,
              e -> assertThat(e.reason()).isEqualTo(Reason.PLATFORM_NOT_AUTOMATIC));
    }
    assertThat(events(envelope)).hasSize(before);
  }

  @Test
  void actorContextEndsWithTheExecutionAndIsNotInherited() throws Exception {
    AuditActor actor = AuditActor.operator(UUID.randomUUID());
    ActorContext.run(actor, () -> assertThat(ActorContext.current()).contains(actor));
    assertThat(ActorContext.current()).isEmpty();
    assertThatThrownBy(() ->
            ActorContext.run(
                actor,
                () -> {
                  throw new IllegalStateException("work failed");
                }))
        .isInstanceOf(IllegalStateException.class);
    assertThat(ActorContext.current()).isEmpty();

    ExecutorService thread = Executors.newSingleThreadExecutor();
    try {
      thread
          .submit(() -> app.append(tenant.account(), actor, envelope, "envelope.viewed", Map.of()))
          .get(30, TimeUnit.SECONDS);
      Optional<AuditActor> next = thread.submit(ActorContext::current).get(30, TimeUnit.SECONDS);
      assertThat(next).isEmpty();
      Optional<AuditActor> child =
          ActorContext.call(
              actor,
              () -> {
                try {
                  return thread.submit(ActorContext::current).get(30, TimeUnit.SECONDS);
                } catch (Exception e) {
                  throw new IllegalStateException(e);
                }
              });
      assertThat(child).isEmpty();
      assertThatThrownBy(() ->
              thread
                  .submit(() ->
                      app.tenants()
                          .call(
                              tenant.account(),
                              status -> app.trail().append(envelope, "envelope.viewed", Map.of())))
                  .get(30, TimeUnit.SECONDS))
          .hasCauseInstanceOf(AuditRejectedException.class);
    } finally {
      thread.shutdownNow();
    }
  }

  @Test
  void anotherActorInsideTheSameExecutionIsRefused() {
    AuditActor first = AuditActor.operator(UUID.randomUUID());
    AuditActor second = AuditActor.operator(UUID.randomUUID());

    assertThat(ActorContext.call(first, () -> ActorContext.call(first, ActorContext::current)))
        .contains(first);
    assertThatThrownBy(() -> ActorContext.run(first, () -> ActorContext.run(second, () -> {})))
        .isInstanceOfSatisfying(
            AuditRejectedException.class,
            e -> assertThat(e.reason()).isEqualTo(Reason.ACTOR_CHANGED));
  }

  // on_behalf_of

  @Test
  void onBehalfOfIsTheAccountWhenTheActorActsInAnAccountThatIsNotItsOwn() throws SQLException {
    UUID orgCredential = UUID.randomUUID();
    List<AuditActor> onBehalf =
        List.of(
            AuditActor.credential(orgCredential, null),
            AuditActor.operator(UUID.randomUUID()),
            AuditActor.supportSession(UUID.randomUUID()));
    List<AuditActor> own =
        List.of(
            AuditActor.credential(UUID.randomUUID(), tenant.accountId()),
            AuditActor.signer(UUID.randomUUID(), tenant.accountId()));

    for (AuditActor actor : onBehalf) {
      AppendedEvent event =
          app.append(tenant.account(), actor, envelope, "envelope.viewed", Map.of());
      assertThat(events(envelope).get((int) event.seq() - 1).onBehalfOf())
          .as(actor.type().value())
          .isEqualTo(tenant.accountId());
    }
    for (AuditActor actor : own) {
      AppendedEvent event =
          app.append(tenant.account(), actor, envelope, "envelope.viewed", Map.of());
      assertThat(events(envelope).get((int) event.seq() - 1).onBehalfOf())
          .as(actor.type().value())
          .isNull();
    }
    // Uma credencial de outra conta (não deveria agir aqui) também fica registrada em nome desta.
    AppendedEvent foreign =
        app.append(
            tenant.account(),
            AuditActor.credential(UUID.randomUUID(), sibling.accountId()),
            envelope,
            "envelope.viewed",
            Map.of());
    assertThat(events(envelope).get((int) foreign.seq() - 1).onBehalfOf())
        .isEqualTo(tenant.accountId());
  }

  @Test
  void onBehalfOfEventsAreVisibleToTheAccountAndNotToSiblingsOrOtherOrganizations()
      throws SQLException {
    app.append(
        tenant.account(),
        AuditActor.operator(UUID.randomUUID()),
        envelope,
        "envelope.viewed",
        Map.of());
    String onBehalf =
        "SELECT count(*) FROM public.audit_event WHERE on_behalf_of IS NOT NULL AND scope_id = '"
            + envelope.id()
            + "'";

    assertThat(visible(tenant.account(), onBehalf)).isPositive();
    assertThat(visible(sibling.account(), onBehalf)).isZero();
    assertThat(visible(stranger.account(), onBehalf)).isZero();
    assertThat(visible(stranger.org(), onBehalf)).isZero();
  }

  /** O banco confere que on_behalf_of é nulo ou a própria conta do evento. */
  @Test
  void onBehalfOfOfAnotherAccountIsRefusedByTheDatabase() throws SQLException {
    List<String> head;
    try (Connection admin = database.admin()) {
      head = AuditFixtures.head(admin, PRODUCTION, envelope);
    }
    String result =
        failureOf(
            database,
            "app_api",
            tenant.account(),
            false,
            c ->
                exec(
                    c,
                    "INSERT INTO public.audit_event (environment, scope_type, scope_id, seq,"
                        + " organization_id, account_id, prev_hash, hash, event_type, occurred_at,"
                        + " actor_type, actor_id, on_behalf_of, payload) VALUES ('production',"
                        + " 'envelope', ?, ?, ?, ?, ?, ?, 'envelope.viewed', now(), 'operator', ?,"
                        + " ?, '{}')",
                    envelope.id(),
                    Long.parseLong(head.get(0)) + 1,
                    tenant.organizationId(),
                    tenant.accountId(),
                    head.get(1),
                    AuditFixtures.someHash(),
                    UUID.randomUUID().toString(),
                    sibling.accountId()));
    assertThat(result).isEqualTo("23514");
  }

  // RLS

  @ParameterizedTest
  @ValueSource(strings = {"app_api", "app_worker", "app_seal"})
  void withoutContextNothingIsVisibleAndTheAdministratorSeesTheRows(String role)
      throws SQLException {
    try (Connection connection = database.connectAs(role)) {
      for (String table : List.of("public.audit_chain", "public.audit_event")) {
        assertThat(AuditFixtures.count(connection, "SELECT count(*) FROM " + table))
            .as(table)
            .isZero();
      }
    }
    try (Connection admin = database.admin()) {
      assertThat(AuditFixtures.count(admin, "SELECT count(*) FROM public.audit_chain"))
          .isPositive();
      assertThat(AuditFixtures.count(admin, "SELECT count(*) FROM public.audit_event"))
          .isPositive();
    }
  }

  @Test
  void siblingAccountDoesNotReadTheScopeAndItsAppendDoesNotFindTheHead() throws SQLException {
    String scopeRows =
        "SELECT count(*) FROM public.audit_event WHERE scope_id = '" + envelope.id() + "'";
    assertThat(visible(tenant.account(), scopeRows)).isPositive();
    assertThat(visible(sibling.account(), scopeRows)).isZero();
    assertThat(visible(stranger.account(), scopeRows)).isZero();

    assertThatThrownBy(() ->
            app.append(
                sibling.account(),
                AuditActor.credential(UUID.randomUUID(), sibling.accountId()),
                envelope,
                "envelope.viewed",
                Map.of()))
        .isInstanceOfSatisfying(
            AuditRejectedException.class,
            e -> assertThat(e.reason()).isEqualTo(Reason.CHAIN_NOT_FOUND));
  }

  /**
   * As variáveis {@code app.*} copiadas para a sessão, com a marca da transação, não abrem a
   * transação seguinte: zero linhas e escrita recusada.
   */
  @Test
  void tenantVariablesCopiedToTheSessionDoNotOpenTheNextTransaction() throws SQLException {
    try (Connection connection = database.connectAs("app_api")) {
      connection.setAutoCommit(false);
      AuditFixtures.openContext(connection, tenant.account());
      try (var statement = connection.createStatement()) {
        statement.execute(
            "SELECT set_config(name, current_setting(name), false) FROM unnest(ARRAY['app.scope',"
                + " 'app.env', 'app.org_id', 'app.account_id', 'app.xact_id']) AS name");
      }
      assertThat(AuditFixtures.count(connection, "SELECT count(*) FROM public.audit_event"))
          .isPositive();
      connection.commit();

      assertThat(AuditFixtures.count(connection, "SELECT count(*) FROM public.audit_chain"))
          .isZero();
      assertThat(AuditFixtures.count(connection, "SELECT count(*) FROM public.audit_event"))
          .isZero();
      String insert =
          "INSERT INTO public.audit_chain (environment, scope_type, scope_id, organization_id,"
              + " account_id) VALUES ('production', 'envelope', ?, ?, ?)";
      try {
        exec(connection, insert, UUID.randomUUID(), tenant.organizationId(), tenant.accountId());
        connection.commit();
        throw new AssertionError("insert with the session variables passed");
      } catch (SQLException e) {
        connection.rollback();
        assertThat(e.getSQLState()).isEqualTo("42501");
      }
    }
  }

  @Test
  void insertWithTheTenantOfAnotherScopeIsRefusedByTheWithCheck() throws SQLException {
    String insert =
        "INSERT INTO public.audit_chain (environment, scope_type, scope_id, organization_id,"
            + " account_id) VALUES (?, 'envelope', ?, ?, ?)";
    for (Tenant other : List.of(sibling, stranger)) {
      assertThat(
              failureOf(
                  database,
                  "app_api",
                  tenant.account(),
                  false,
                  c ->
                      exec(
                          c,
                          insert,
                          PRODUCTION,
                          UUID.randomUUID(),
                          other.organizationId(),
                          other.accountId())))
          .isEqualTo("42501");
    }
    assertThat(
            failureOf(
                database,
                "app_api",
                tenant.account(),
                false,
                c ->
                    exec(
                        c,
                        insert,
                        "sandbox",
                        UUID.randomUUID(),
                        tenant.organizationId(),
                        tenant.accountId())))
        .as("other environment")
        .isEqualTo("42501");
  }

  // Fora de transação

  /**
   * Com {@code SUPPORTS} sem transação em curso, o append e a cabeça falham antes de qualquer SQL.
   */
  @Test
  void appendAndStartChainOutsideATransactionFailBeforeAnySql() throws SQLException {
    SupportsCaller caller = single.context().getBean(SupportsCaller.class);
    AuditActor actor = AuditActor.operator(UUID.randomUUID());
    int before = events(envelope).size();

    for (Runnable call :
        List.<Runnable>of(
            () -> ActorContext.call(actor, () -> caller.record(envelope)),
            () -> caller.start(AuditScope.envelope(UUID.randomUUID())),
            () ->
                ActorContext.call(
                    actor, () -> single.trail().append(envelope, "envelope.viewed", Map.of())))) {
      String marker = "marker-" + UUID.randomUUID();
      single.jdbc().queryForObject("SELECT '" + marker + "'", String.class);
      assertThatThrownBy(call::run).isInstanceOf(AuditOutsideTransactionException.class);
      assertThat(lastQueryOfTheSinglePool()).contains(marker);
    }
    assertThat(events(envelope)).hasSize(before);
  }

  @Test
  void startChainChecksTheScopeAgainstTheTenantContext() {
    assertThatThrownBy(() -> app.startChain(tenant.org(), AuditScope.envelope(UUID.randomUUID())))
        .isInstanceOfSatisfying(
            AuditRejectedException.class,
            e -> assertThat(e.reason()).isEqualTo(Reason.SCOPE_MISMATCH));
    assertThatThrownBy(
            () -> app.startChain(tenant.account(), AuditScope.account(sibling.accountId())))
        .isInstanceOfSatisfying(
            AuditRejectedException.class,
            e -> assertThat(e.reason()).isEqualTo(Reason.SCOPE_MISMATCH));
    assertThatThrownBy(() -> app.startChain(tenant.account(), envelope))
        .isInstanceOfSatisfying(
            AuditRejectedException.class,
            e -> assertThat(e.reason()).isEqualTo(Reason.CHAIN_EXISTS));
    // A cadeia da conta nasce no escopo org da organização, na criação da conta.
    app.startChain(
        TenantScope.org(PRODUCTION, sibling.organizationId()),
        AuditScope.account(sibling.accountId()));
  }

  private static String uncheckedLastQuery() {
    try {
      return lastQueryOfTheSinglePool();
    } catch (SQLException e) {
      throw new IllegalStateException(e);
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
}
