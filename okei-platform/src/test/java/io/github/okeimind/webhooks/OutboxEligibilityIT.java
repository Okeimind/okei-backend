package io.github.okeimind.webhooks;

import static io.github.okeimind.audit.AuditEventTypes.ACCOUNT_CREATED;
import static io.github.okeimind.audit.AuditEventTypes.CREDENTIAL_CREATED;
import static io.github.okeimind.audit.AuditEventTypes.ENVELOPE_CREATED;
import static io.github.okeimind.audit.AuditEventTypes.ENVELOPE_SENT;
import static io.github.okeimind.audit.AuditEventTypes.ORGANIZATION_DEACTIVATED;
import static io.github.okeimind.audit.AuditEventTypes.OTP_ATTEMPTED;
import static io.github.okeimind.audit.AuditEventTypes.SIGNER_ADDED;
import static io.github.okeimind.webhooks.OutboxFixtures.PRODUCTION;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.audit.ActorContext;
import io.github.okeimind.audit.AppendedEvent;
import io.github.okeimind.audit.AuditCatalog;
import io.github.okeimind.audit.AuditScope;
import io.github.okeimind.db.MigratedPostgres;
import io.github.okeimind.webhooks.OutboxFixtures.Tenant;
import io.github.okeimind.webhooks.OutboxRejectedException.Reason;
import java.sql.Connection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.FieldSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Todo evento de tipo de webhook entra no outbox, sem consulta a endpoint nem a inscrição, e nenhum
 * evento de conta, de credencial, de organização ou sem a marca entra. A lista de tipos é fixa
 * aqui, nunca lida do catálogo que ela confere.
 */
@Testcontainers
class OutboxEligibilityIT {

  @Container private static final PostgreSQLContainer POSTGRES = MigratedPostgres.newContainer();

  static final List<String> WEBHOOK_TYPES = List.copyOf(OutboxFixtures.WEBHOOK_TYPES.keySet());

  private static MigratedPostgres database;
  private static OutboxApp app;
  private static Tenant tenant;

  @BeforeAll
  static void start() throws Exception {
    database = MigratedPostgres.migrate(POSTGRES);
    app = OutboxApp.start(database, "app_api", 4);
    tenant = OutboxFixtures.account(database, OutboxFixtures.organization(database), PRODUCTION);
  }

  @AfterAll
  static void stop() {
    if (app != null) {
      app.close();
    }
  }

  private static UUID envelopeWithChain() throws Exception {
    UUID envelope = OutboxFixtures.envelope(database, tenant);
    app.startChain(tenant.account(), AuditScope.envelope(envelope));
    return envelope;
  }

  private static List<String> outboxTypes(UUID envelope) throws Exception {
    try (Connection admin = database.admin()) {
      return OutboxFixtures.rows(
          admin, "SELECT type FROM public.outbox_event WHERE envelope_id = ? ORDER BY 1", envelope);
    }
  }

  @Test
  void theCatalogMarksExactlyTheExpectedWebhookTypes() {
    assertThat(AuditCatalog.types().stream().filter(AuditCatalog.EventType::webhook))
        .extracting(AuditCatalog.EventType::name)
        .containsExactlyInAnyOrderElementsOf(WEBHOOK_TYPES);
  }

  @ParameterizedTest(name = "{0}")
  @FieldSource("WEBHOOK_TYPES")
  void eachWebhookTypeWrittenToTheTrailMakesExactlyOneOutboxRow(String type) throws Exception {
    UUID envelope = envelopeWithChain();
    UUID signer = UUID.randomUUID();
    app.appendAndOutbox(
        tenant.account(),
        tenant.actor(),
        AuditScope.envelope(envelope),
        type,
        OutboxFixtures.trailData(type, signer),
        OutboxFixtures.payload(type, signer));

    assertThat(outboxTypes(envelope)).containsExactly(type);
  }

  static Stream<String> envelopeTypesWithoutTheMark() {
    return Stream.of(SIGNER_ADDED, ENVELOPE_SENT, OTP_ATTEMPTED);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("envelopeTypesWithoutTheMark")
  void envelopeEventWithoutTheWebhookMarkIsRefusedBeforeWriting(String type) throws Exception {
    UUID envelope = envelopeWithChain();
    UUID signer = UUID.randomUUID();

    assertThatThrownBy(() ->
            app.appendAndOutbox(
                tenant.account(),
                tenant.actor(),
                AuditScope.envelope(envelope),
                type,
                OutboxFixtures.trailData(type, signer),
                OutboxFixtures.envelopePayload().status("in_progress")))
        .isInstanceOfSatisfying(
            OutboxRejectedException.class,
            e -> assertThat(e.reason()).isEqualTo(Reason.NOT_WEBHOOK_TYPE))
        .hasNoCause();
    assertThat(outboxTypes(envelope)).isEmpty();
  }

  static Stream<AppendedEvent> accountCredentialAndOrganizationEvents() {
    UUID account = UUID.randomUUID();
    UUID organization = UUID.randomUUID();
    String hash = "0".repeat(64);
    return Stream.of(
        new AppendedEvent(PRODUCTION, AuditScope.account(account), 1, hash, ACCOUNT_CREATED),
        new AppendedEvent(PRODUCTION, AuditScope.account(account), 2, hash, CREDENTIAL_CREATED),
        new AppendedEvent(
            PRODUCTION, AuditScope.organization(organization), 1, hash, ORGANIZATION_DEACTIVATED));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("accountCredentialAndOrganizationEvents")
  void accountCredentialAndOrganizationEventsNeverEnterTheOutbox(AppendedEvent event)
      throws Exception {
    long before = totalRows();
    assertThatThrownBy(() ->
            app.tenants()
                .run(
                    tenant.account(),
                    status ->
                        ActorContext.run(
                            tenant.actor(),
                            () ->
                                app.outbox()
                                    .outbox(
                                        event,
                                        OutboxFixtures.envelopePayload().status("in_progress")))))
        .isInstanceOfSatisfying(
            OutboxRejectedException.class,
            e -> assertThat(e.reason()).isEqualTo(Reason.NOT_WEBHOOK_TYPE));
    assertThat(totalRows()).isEqualTo(before);
  }

  @Test
  void webhookTypeOutsideTheEnvelopeScopeIsRefused() throws Exception {
    AppendedEvent event =
        new AppendedEvent(
            PRODUCTION,
            AuditScope.account(tenant.accountId()),
            1,
            "0".repeat(64),
            ENVELOPE_CREATED);
    long before = totalRows();
    assertThatThrownBy(() ->
            app.tenants()
                .run(
                    tenant.account(),
                    status ->
                        app.outbox()
                            .outbox(event, OutboxFixtures.envelopePayload().status("in_progress"))))
        .isInstanceOfSatisfying(
            OutboxRejectedException.class,
            e -> assertThat(e.reason()).isEqualTo(Reason.NOT_ENVELOPE_SCOPE));
    assertThat(totalRows()).isEqualTo(before);
  }

  @Test
  void directInsertWithoutEnvelopeByTheApiRoleIsRefused() throws Exception {
    UUID envelope = envelopeWithChain();
    String withoutEnvelope =
        OutboxFixtures.failureOf(
            database,
            "app_api",
            tenant.account(),
            false,
            connection ->
                OutboxFixtures.insertOutbox(
                    connection,
                    OutboxFixtures.v7(),
                    tenant.organizationId(),
                    tenant.accountId(),
                    PRODUCTION,
                    null,
                    1,
                    ACCOUNT_CREATED));
    assertThat(withoutEnvelope).isEqualTo("23502");

    // O controle grava antes o evento de trilha do envelope: o banco não aceita outbox sem ele.
    long seq =
        app.append(
                tenant.account(),
                tenant.actor(),
                AuditScope.envelope(envelope),
                ENVELOPE_CREATED,
                Map.of())
            .seq();

    String control =
        OutboxFixtures.failureOf(
            database,
            "app_api",
            tenant.account(),
            false,
            connection ->
                OutboxFixtures.insertOutbox(
                    connection,
                    OutboxFixtures.v7(),
                    tenant.organizationId(),
                    tenant.accountId(),
                    PRODUCTION,
                    envelope,
                    seq,
                    ENVELOPE_CREATED));
    assertThat(control).isNull();
  }

  private static long totalRows() throws Exception {
    try (Connection admin = database.admin()) {
      return OutboxFixtures.count(admin, "SELECT count(*) FROM public.outbox_event");
    }
  }
}
