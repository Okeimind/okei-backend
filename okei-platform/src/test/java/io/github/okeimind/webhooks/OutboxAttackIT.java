package io.github.okeimind.webhooks;

import static io.github.okeimind.audit.AuditEventTypes.ENVELOPE_CREATED;
import static io.github.okeimind.audit.AuditEventTypes.OTP_SENT;
import static io.github.okeimind.webhooks.OutboxFixtures.PRODUCTION;
import static io.github.okeimind.webhooks.OutboxFixtures.SANDBOX;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.audit.ActorContext;
import io.github.okeimind.audit.AppendedEvent;
import io.github.okeimind.audit.AuditScope;
import io.github.okeimind.db.MigratedPostgres;
import io.github.okeimind.tenancy.TenantScope;
import io.github.okeimind.webhooks.OutboxFixtures.Tenant;
import io.github.okeimind.webhooks.OutboxRejectedException.Reason;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Ataques ao outbox por SQL direto com os papéis reais de runtime e pelo escritor real: matriz de
 * privilégios fixa, inserções de outro tenant, de envelope de outra conta ou de outro ambiente, ids
 * e sequências repetidos, id fora da versão 7, alteração de linha gravada, isolamento entre contas,
 * organizações e ambientes, e canários de dado pessoal fora do payload e da tabela.
 */
@Testcontainers
class OutboxAttackIT {

  @Container private static final PostgreSQLContainer POSTGRES = MigratedPostgres.newContainer();

  /** Privilégios dos papéis de runtime na tabela, fixos aqui. */
  private static final List<String> EXPECTED_GRANTS =
      List.of(
          "app_api INSERT",
          "app_api SELECT",
          "app_seal INSERT",
          "app_seal SELECT",
          "app_worker INSERT",
          "app_worker SELECT");

  private static final List<String> RUNTIME_ROLES =
      List.of("app_api", "app_worker", "app_seal", "app_validator");

  private static final List<String> PRIVILEGES =
      List.of("SELECT", "INSERT", "UPDATE", "DELETE", "TRUNCATE", "REFERENCES", "TRIGGER");

  private static final SecureRandom RANDOM = new SecureRandom();

  private static MigratedPostgres database;
  private static OutboxApp app;

  /** Conta A e a irmã B na mesma organização, C em outra organização, A no sandbox. */
  private static Tenant a;

  private static Tenant b;
  private static Tenant c;
  private static Tenant aSandbox;
  private static UUID envelopeA;
  private static UUID envelopeB;
  private static UUID envelopeC;
  private static UUID envelopeASandbox;

  @BeforeAll
  static void start() throws Exception {
    database = MigratedPostgres.migrate(POSTGRES);
    app = OutboxApp.start(database, "app_api", 4);
    UUID org = OutboxFixtures.organization(database);
    UUID other = OutboxFixtures.organization(database);
    a = OutboxFixtures.account(database, org, PRODUCTION);
    b = OutboxFixtures.account(database, org, PRODUCTION);
    c = OutboxFixtures.account(database, other, PRODUCTION);
    aSandbox = OutboxFixtures.account(database, org, SANDBOX);
    envelopeA = envelopeWithEvent(a);
    envelopeB = envelopeWithEvent(b);
    envelopeC = envelopeWithEvent(c);
    envelopeASandbox = envelopeWithEvent(aSandbox);
  }

  @AfterAll
  static void stop() {
    if (app != null) {
      app.close();
    }
  }

  /** Envelope com o evento de criação na trilha e no outbox. */
  private static UUID envelopeWithEvent(Tenant tenant) throws Exception {
    UUID envelope = OutboxFixtures.envelope(database, tenant);
    app.startChain(tenant.account(), AuditScope.envelope(envelope));
    app.appendAndOutbox(
        tenant.account(),
        tenant.actor(),
        AuditScope.envelope(envelope),
        ENVELOPE_CREATED,
        Map.of(),
        OutboxPayload.empty().status("in_progress"));
    return envelope;
  }

  private static long nextSequence() {
    return 1_000_000L + RANDOM.nextInt(1_000_000_000);
  }

  // Matriz de privilégios

  @Test
  void runtimeRolesOnlyReadAndInsertWithoutDispatchedAt() throws Exception {
    try (Connection admin = database.admin()) {
      assertThat(grants(admin)).containsExactlyElementsOf(EXPECTED_GRANTS);
      for (String role : List.of("app_api", "app_worker", "app_seal")) {
        assertThat(
                OutboxFixtures.rows(
                    admin,
                    "SELECT has_column_privilege(?, 'public.outbox_event', 'dispatched_at',"
                        + " 'INSERT')",
                    role))
            .as(role)
            .containsExactly("f");
      }
    }
  }

  static List<String> grants(Connection admin) throws Exception {
    try (PreparedStatement statement =
        admin.prepareStatement(
            """
            SELECT role_name || ' ' || privilege
              FROM unnest(?::text[]) AS role_name, unnest(?::text[]) AS privilege
             WHERE CASE WHEN privilege IN ('SELECT', 'INSERT', 'UPDATE', 'REFERENCES')
                        THEN has_any_column_privilege(role_name, 'public.outbox_event', privilege)
                        ELSE has_table_privilege(role_name, 'public.outbox_event', privilege)
                   END
             ORDER BY 1
            """)) {
      statement.setArray(1, admin.createArrayOf("text", RUNTIME_ROLES.toArray()));
      statement.setArray(2, admin.createArrayOf("text", PRIVILEGES.toArray()));
      List<String> found = new ArrayList<>();
      try (var result = statement.executeQuery()) {
        while (result.next()) {
          found.add(result.getString(1));
        }
      }
      return found;
    }
  }

  // Inserções diretas pelos papéis de runtime

  static Stream<String> writingRoles() {
    return Stream.of("app_api", "app_worker", "app_seal");
  }

  private static @Nullable String insertAs(
      String role, TenantScope context, UUID eventId, Tenant row, UUID envelope, long sequence)
      throws Exception {
    return OutboxFixtures.failureOf(
        database,
        role,
        context,
        false,
        connection ->
            OutboxFixtures.insertOutbox(
                connection,
                eventId,
                row.organizationId(),
                row.accountId(),
                row.environment(),
                envelope,
                sequence,
                ENVELOPE_CREATED,
                "{}"));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("writingRoles")
  void legitimateInsertPasses(String role) throws Exception {
    assertThat(insertAs(role, a.account(), OutboxFixtures.v7(), a, envelopeA, nextSequence()))
        .isNull();
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("writingRoles")
  void insertWithAnotherTenantIsRefusedByThePolicy(String role) throws Exception {
    Tenant otherEnvironment = new Tenant(a.organizationId(), a.accountId(), SANDBOX);
    Tenant otherOrganization = new Tenant(c.organizationId(), a.accountId(), PRODUCTION);
    for (Tenant row : List.of(otherEnvironment, b, otherOrganization)) {
      assertThat(insertAs(role, a.account(), OutboxFixtures.v7(), row, envelopeA, nextSequence()))
          .as(row.toString())
          .isEqualTo("42501");
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("writingRoles")
  void insertWithATrioDifferentFromTheEnvelopeIsRefused(String role) throws Exception {
    // Linha com o tenant do contexto e envelope de outra conta, de outra organização ou do outro
    // ambiente: a política aceita o tenant, a chave do envelope recusa.
    assertThat(insertAs(role, a.account(), OutboxFixtures.v7(), a, envelopeB, nextSequence()))
        .isEqualTo("23503");
    assertThat(insertAs(role, a.account(), OutboxFixtures.v7(), a, envelopeC, nextSequence()))
        .isEqualTo("23503");
    assertThat(
            insertAs(role, a.account(), OutboxFixtures.v7(), a, envelopeASandbox, nextSequence()))
        .isEqualTo("23503");
    assertThat(
            insertAs(
                role, aSandbox.account(), OutboxFixtures.v7(), aSandbox, envelopeA, nextSequence()))
        .isEqualTo("23503");
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("writingRoles")
  void repeatedEventIdAndRepeatedSequenceAreRefused(String role) throws Exception {
    UUID existing = existingEventId(envelopeA);
    assertThat(insertAs(role, a.account(), existing, a, envelopeA, nextSequence()))
        .isEqualTo("23505");
    assertThat(insertAs(role, a.account(), OutboxFixtures.v7(), a, envelopeA, 1))
        .as("(envelope_id, sequence) repetido")
        .isEqualTo("23505");
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("writingRoles")
  void eventIdOutsideVersionSevenIsRefused(String role) throws Exception {
    assertThat(insertAs(role, a.account(), UUID.randomUUID(), a, envelopeA, nextSequence()))
        .isEqualTo("23514");
    UUID v7 = OutboxFixtures.v7();
    UUID wrongVariant =
        new UUID(v7.getMostSignificantBits(), v7.getLeastSignificantBits() & 0x3FFFFFFFFFFFFFFFL);
    assertThat(insertAs(role, a.account(), wrongVariant, a, envelopeA, nextSequence()))
        .isEqualTo("23514");
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("writingRoles")
  void rowsAreNeverChangedDeletedOrEmptiedByRuntimeRoles(String role) throws Exception {
    UUID existing = existingEventId(envelopeA);
    Map<String, String> attacks = new LinkedHashMap<>();
    attacks.put("payload", "UPDATE public.outbox_event SET payload = '{}' WHERE event_id = ?");
    attacks.put("type", "UPDATE public.outbox_event SET type = 'signer.signed' WHERE event_id = ?");
    attacks.put(
        "dispatched_at", "UPDATE public.outbox_event SET dispatched_at = now() WHERE event_id = ?");
    attacks.put("delete", "DELETE FROM public.outbox_event WHERE event_id = ?");
    for (Map.Entry<String, String> attack : attacks.entrySet()) {
      assertThat(
              OutboxFixtures.failureOf(
                  database,
                  role,
                  a.account(),
                  false,
                  connection -> OutboxFixtures.exec(connection, attack.getValue(), existing)))
          .as(attack.getKey())
          .isEqualTo("42501");
    }
    assertThat(
            OutboxFixtures.failureOf(
                database,
                role,
                a.account(),
                false,
                connection -> OutboxFixtures.exec(connection, "TRUNCATE public.outbox_event")))
        .isEqualTo("42501");
    assertThat(
            OutboxFixtures.failureOf(
                database,
                role,
                a.account(),
                false,
                connection ->
                    OutboxFixtures.exec(
                        connection,
                        "INSERT INTO public.outbox_event (event_id, organization_id, account_id,"
                            + " environment, envelope_id, sequence, type, payload, created_at,"
                            + " dispatched_at) VALUES (?, ?, ?, ?, ?, ?, 'envelope.created',"
                            + " '{}', now(), now())",
                        OutboxFixtures.v7(),
                        a.organizationId(),
                        a.accountId(),
                        PRODUCTION,
                        envelopeA,
                        nextSequence())))
        .as("dispatched_at na inserção")
        .isEqualTo("42501");
  }

  @Test
  void validatorRoleHasNoAccess() throws Exception {
    assertThat(
            OutboxFixtures.failureOf(
                database,
                "app_validator",
                null,
                false,
                connection ->
                    OutboxFixtures.rows(connection, "SELECT count(*) FROM public.outbox_event")))
        .isEqualTo("42501");
  }

  private static UUID existingEventId(UUID envelope) throws Exception {
    try (Connection admin = database.admin()) {
      return UUID.fromString(
          OutboxFixtures.rows(
                  admin,
                  "SELECT event_id FROM public.outbox_event WHERE envelope_id = ? AND sequence = 1",
                  envelope)
              .getFirst());
    }
  }

  // Isolamento

  @ParameterizedTest(name = "{0}")
  @ValueSource(strings = {"app_api", "app_worker", "app_seal"})
  void accountScopeSeesOnlyItsOwnRows(String role) throws Exception {
    List<String> seen = new ArrayList<>();
    String failure =
        OutboxFixtures.failureOf(
            database,
            role,
            a.account(),
            false,
            connection ->
                seen.addAll(
                    OutboxFixtures.rows(
                        connection,
                        "SELECT DISTINCT envelope_id FROM public.outbox_event ORDER BY 1")));
    assertThat(failure).isNull();
    assertThat(seen).contains(envelopeA.toString());
    assertThat(seen)
        .doesNotContain(envelopeB.toString(), envelopeC.toString(), envelopeASandbox.toString());

    List<String> sandbox = new ArrayList<>();
    OutboxFixtures.failureOf(
        database,
        role,
        aSandbox.account(),
        false,
        connection ->
            sandbox.addAll(
                OutboxFixtures.rows(
                    connection, "SELECT DISTINCT envelope_id FROM public.outbox_event")));
    assertThat(sandbox).containsExactly(envelopeASandbox.toString());

    List<String> withoutContext = new ArrayList<>();
    OutboxFixtures.failureOf(
        database,
        role,
        null,
        false,
        connection ->
            withoutContext.addAll(
                OutboxFixtures.rows(connection, "SELECT event_id FROM public.outbox_event")));
    assertThat(withoutContext).isEmpty();
  }

  @Test
  void writerWithTheContextOfAnotherAccountIsRefused() throws Exception {
    // O evento é do envelope de A e o contexto é o de B: o tenant da linha vem do contexto, e a
    // chave do envelope recusa a linha.
    AppendedEvent ofA =
        new AppendedEvent(
            PRODUCTION, AuditScope.envelope(envelopeA), 900, "0".repeat(64), ENVELOPE_CREATED);
    long before = total();
    assertThatThrownBy(() ->
            app.tenants()
                .run(
                    b.account(),
                    status ->
                        app.outbox().outbox(ofA, OutboxPayload.empty().status("in_progress"))))
        .isInstanceOfSatisfying(
            OutboxRejectedException.class,
            e -> {
              assertThat(e.reason()).isEqualTo(Reason.WRITE_FAILED);
              assertThat(e.sqlState()).isEqualTo("23503");
            })
        .hasNoCause();

    AppendedEvent sandboxEvent =
        new AppendedEvent(
            SANDBOX, AuditScope.envelope(envelopeASandbox), 901, "0".repeat(64), ENVELOPE_CREATED);
    assertThatThrownBy(() ->
            app.tenants()
                .run(
                    a.account(),
                    status ->
                        app.outbox()
                            .outbox(sandboxEvent, OutboxPayload.empty().status("in_progress"))))
        .isInstanceOfSatisfying(
            OutboxRejectedException.class,
            e -> assertThat(e.reason()).isEqualTo(Reason.SCOPE_MISMATCH));
    assertThat(total()).isEqualTo(before);
  }

  @Test
  void organizationScopeIsRefusedAndTheTargetAccountScopeKeepsTheEventInTheTargetAccount()
      throws Exception {
    UUID envelope = OutboxFixtures.envelope(database, b);
    app.startChain(b.account(), AuditScope.envelope(envelope));
    AppendedEvent appended =
        new AppendedEvent(
            PRODUCTION, AuditScope.envelope(envelope), 1, "0".repeat(64), ENVELOPE_CREATED);
    assertThatThrownBy(() ->
            app.tenants()
                .run(
                    b.org(),
                    status ->
                        app.outbox().outbox(appended, OutboxPayload.empty().status("in_progress"))))
        .isInstanceOfSatisfying(
            OutboxRejectedException.class,
            e -> assertThat(e.reason()).isEqualTo(Reason.SCOPE_MISMATCH));

    // A credencial de organização age na conta-alvo pelo escopo account dela.
    OutboxEvent event =
        app.tenants()
            .call(
                b.account(),
                status ->
                    ActorContext.call(
                        io.github.okeimind.audit.AuditActor.credential(UUID.randomUUID(), null),
                        () ->
                            app.outbox()
                                .outbox(
                                    app.trail()
                                        .append(
                                            AuditScope.envelope(envelope),
                                            ENVELOPE_CREATED,
                                            Map.of()),
                                    OutboxPayload.empty().status("in_progress"))));
    try (Connection admin = database.admin()) {
      assertThat(
              OutboxFixtures.rows(
                  admin,
                  "SELECT account_id FROM public.outbox_event WHERE event_id = ?",
                  event.eventId()))
          .containsExactly(b.accountId().toString());
    }
  }

  // Canários

  @Test
  void canariesInTheTrailEventAndInTheContextNeverReachThePayloadOrTheTable() throws Exception {
    OutboxCanaries canaries = new OutboxCanaries();
    UUID envelope = OutboxFixtures.envelope(database, a);
    app.startChain(a.account(), AuditScope.envelope(envelope));
    UUID signer = UUID.randomUUID();
    for (String canary : canaries.values()) {
      // O canário no lugar do destino mascarado é recusado antes de gravar.
      assertThatThrownBy(() ->
              app.appendAndOutbox(
                  a.account(),
                  a.actor(),
                  AuditScope.envelope(envelope),
                  OTP_SENT,
                  OutboxFixtures.trailData(OTP_SENT, signer),
                  OutboxPayload.empty().signer(signer).channel("email").maskedDestination(canary)))
          .isInstanceOfSatisfying(
              OutboxRejectedException.class,
              e -> assertThat(e.reason()).isEqualTo(Reason.INVALID_FIELD));
      for (String field : List.of("status", "channel")) {
        OutboxPayload payload =
            field.equals("status")
                ? OutboxPayload.empty().status(canary)
                : OutboxPayload.empty()
                    .signer(signer)
                    .channel(canary)
                    .maskedDestination("c***@example.com");
        String type = field.equals("status") ? ENVELOPE_CREATED : OTP_SENT;
        assertThatThrownBy(() ->
                app.appendAndOutbox(
                    a.account(),
                    a.actor(),
                    AuditScope.envelope(envelope),
                    type,
                    OutboxFixtures.trailData(type, signer),
                    payload))
            .isInstanceOf(OutboxRejectedException.class);
      }
    }
    // Um evento legítimo com o HMAC dos canários na trilha: o payload não leva nada da trilha.
    app.appendAndOutbox(
        a.account(),
        a.actor(),
        AuditScope.envelope(envelope),
        OTP_SENT,
        Map.of(
            "signer_id",
            signer.toString(),
            "channel",
            "sms",
            "destination_hmac",
            canaries.hmac(),
            "ip_hmac",
            canaries.hmac()),
        OutboxPayload.empty().signer(signer).channel("sms").maskedDestination("+55 ** *****-0000"));

    try (Connection admin = database.admin()) {
      String table =
          String.join(
              "\n",
              OutboxFixtures.rows(admin, "SELECT t::text FROM public.outbox_event t ORDER BY 1"));
      for (String canary : canaries.values()) {
        assertThat(table).doesNotContain(canary);
      }
      assertThat(table).doesNotContain(canaries.hmac());
      List<String> payload =
          OutboxFixtures.rows(
              admin,
              "SELECT jsonb_object_keys(payload) FROM public.outbox_event WHERE envelope_id = ?"
                  + " ORDER BY 1",
              envelope);
      assertThat(payload)
          .containsExactly(
              "account_id",
              "channel",
              "envelope_id",
              "event_id",
              "masked_destination",
              "signer_id",
              "type");
    }
  }

  private static long total() throws Exception {
    try (Connection admin = database.admin()) {
      return OutboxFixtures.count(admin, "SELECT count(*) FROM public.outbox_event");
    }
  }
}
