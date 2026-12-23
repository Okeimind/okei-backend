package io.github.okeimind.webhooks;

import static io.github.okeimind.audit.AuditEventTypes.ENVELOPE_CREATED;
import static io.github.okeimind.audit.AuditEventTypes.ENVELOPE_SENT;
import static io.github.okeimind.audit.AuditEventTypes.SIGNER_ADDED;
import static io.github.okeimind.audit.AuditEventTypes.SIGNER_REMINDED;
import static io.github.okeimind.webhooks.OutboxFixtures.PRODUCTION;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.audit.AppendedEvent;
import io.github.okeimind.audit.AuditActor;
import io.github.okeimind.audit.AuditScope;
import io.github.okeimind.db.MigratedPostgres;
import io.github.okeimind.shared.Jcs;
import io.github.okeimind.webhooks.OutboxFixtures.Tenant;
import java.sql.Connection;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Escrita do outbox pelo escritor real, com o papel da API: cada evento de webhook tem no outbox o
 * mesmo {@code seq} e o mesmo tipo do evento de trilha da mesma transação, um {@code event_id}
 * UUIDv7 e o {@code created_at} do relógio injetado; sem transação, o escritor recusa antes de
 * gravar.
 */
@Testcontainers
class OutboxWriteIT {

  @Container private static final PostgreSQLContainer POSTGRES = MigratedPostgres.newContainer();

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

  @Test
  void eachWebhookEventHasTheSeqAndTheTypeOfTheTrailEventOfTheSameTransaction() throws Exception {
    UUID envelope = envelopeWithChain();
    AuditActor actor = tenant.actor();
    UUID signer = UUID.randomUUID();
    AuditScope scope = AuditScope.envelope(envelope);
    List<String> nonWebhook = List.of(SIGNER_ADDED, ENVELOPE_SENT, SIGNER_REMINDED);
    List<OutboxEvent> written = new ArrayList<>();
    int other = 0;
    for (String type : OutboxFixtures.WEBHOOK_TYPES.keySet()) {
      written.add(
          app.appendAndOutbox(
              tenant.account(),
              actor,
              scope,
              type,
              OutboxFixtures.trailData(type, signer),
              OutboxFixtures.payload(type, signer)));
      // Um evento sem marca de webhook entre dois de webhook deixa lacuna na sequência.
      String gap = nonWebhook.get(other++ % nonWebhook.size());
      app.append(tenant.account(), actor, scope, gap, OutboxFixtures.trailData(gap, signer));
    }

    try (Connection admin = database.admin()) {
      List<String> joined =
          OutboxFixtures.rows(
              admin,
              "SELECT e.seq, e.event_type, o.sequence, o.type FROM public.audit_event e"
                  + " LEFT JOIN public.outbox_event o ON o.envelope_id = e.scope_id"
                  + " AND o.sequence = e.seq AND o.environment = e.environment"
                  + " WHERE e.scope_type = 'envelope' AND e.scope_id = ? ORDER BY e.seq",
              envelope);
      assertThat(joined)
          .containsExactly(
              "1 envelope.created 1 envelope.created",
              "2 signer.added null null",
              "3 signer.viewed 3 signer.viewed",
              "4 envelope.sent null null",
              "5 otp.sent 5 otp.sent",
              "6 signer.reminded null null",
              "7 signer.signed 7 signer.signed",
              "8 signer.added null null",
              "9 signer.refused 9 signer.refused",
              "10 envelope.sent null null",
              "11 envelope.canceled 11 envelope.canceled",
              "12 signer.reminded null null",
              "13 envelope.expired 13 envelope.expired",
              "14 signer.added null null",
              "15 envelope.completed 15 envelope.completed",
              "16 envelope.sent null null");
      assertThat(
              OutboxFixtures.count(
                  admin,
                  "SELECT count(*) FROM public.outbox_event o WHERE o.envelope_id = ? AND NOT"
                      + " EXISTS (SELECT 1 FROM public.audit_event e WHERE e.scope_type ="
                      + " 'envelope' AND e.scope_id = o.envelope_id AND e.seq = o.sequence AND"
                      + " e.event_type = o.type AND e.environment = o.environment)",
                  envelope))
          .as("outbox sem trilha")
          .isZero();

      for (OutboxEvent event : written) {
        assertThat(event.envelopeId()).isEqualTo(envelope);
        assertThat(event.eventId().version()).isEqualTo(7);
        List<String> row =
            OutboxFixtures.rows(
                admin,
                "SELECT organization_id, account_id, environment, sequence, type, payload::text,"
                    + " dispatched_at FROM public.outbox_event WHERE event_id = ?",
                event.eventId());
        assertThat(row).hasSize(1);
        String[] columns = row.getFirst().split(" ", 6);
        assertThat(columns[0]).isEqualTo(tenant.organizationId().toString());
        assertThat(columns[1]).isEqualTo(tenant.accountId().toString());
        assertThat(columns[2]).isEqualTo(PRODUCTION);
        assertThat(Long.parseLong(columns[3])).isEqualTo(event.sequence());
        assertThat(columns[4]).isEqualTo(event.type());
        assertThat(columns[5]).endsWith(" null");
        @SuppressWarnings("unchecked")
        Map<String, Object> payload =
            (Map<String, Object>)
                Jcs.parse(columns[5].substring(0, columns[5].length() - " null".length()));
        assertThat(payload)
            .containsEntry("event_id", event.eventId().toString())
            .containsEntry("type", event.type())
            .containsEntry("envelope_id", envelope.toString())
            .containsEntry("account_id", tenant.accountId().toString());
      }
    }
  }

  @ParameterizedTest(name = "relógio em {0}")
  @ValueSource(strings = {"PT0S", "PT0.5S", "PT0.123456S"})
  void createdAtAndOccurredAtComeFromTheSameInjectedClock(String offset) throws Exception {
    UUID envelope = envelopeWithChain();
    Instant now = OutboxApp.START.plus(Duration.ofDays(1)).plus(Duration.parse(offset));
    app.clock().set(now);
    try {
      OutboxEvent event =
          app.appendAndOutbox(
              tenant.account(),
              tenant.actor(),
              AuditScope.envelope(envelope),
              ENVELOPE_CREATED,
              Map.of(),
              OutboxFixtures.envelopePayload().status("in_progress"));
      try (Connection admin = database.admin();
          var statement =
              admin.prepareStatement(
                  "SELECT o.created_at, e.occurred_at FROM public.outbox_event o JOIN"
                      + " public.audit_event e ON e.scope_id = o.envelope_id AND e.seq = o.sequence"
                      + " WHERE o.event_id = ?")) {
        statement.setObject(1, event.eventId());
        try (var result = statement.executeQuery()) {
          assertThat(result.next()).isTrue();
          assertThat(result.getObject(1, OffsetDateTime.class).toInstant())
              .isEqualTo(now.truncatedTo(ChronoUnit.MICROS));
          assertThat(result.getObject(2, OffsetDateTime.class).toInstant())
              .isEqualTo(now.truncatedTo(ChronoUnit.MILLIS));
        }
      }
      assertThat(event.eventId().version()).isEqualTo(7);
    } finally {
      app.clock().set(OutboxApp.START);
    }
  }

  @Test
  void writerCalledWithoutATransactionIsRefusedBeforeWriting() throws Exception {
    UUID envelope = envelopeWithChain();
    AppendedEvent appended =
        app.append(
            tenant.account(),
            tenant.actor(),
            AuditScope.envelope(envelope),
            ENVELOPE_CREATED,
            Map.of());

    assertThatThrownBy(() ->
            app.outbox().outbox(appended, OutboxFixtures.envelopePayload().status("in_progress")))
        .isInstanceOf(OutboxOutsideTransactionException.class)
        .hasNoCause();

    try (Connection admin = database.admin()) {
      assertThat(
              OutboxFixtures.count(
                  admin,
                  "SELECT count(*) FROM public.outbox_event WHERE envelope_id = ?",
                  envelope))
          .isZero();
    }
  }
}
