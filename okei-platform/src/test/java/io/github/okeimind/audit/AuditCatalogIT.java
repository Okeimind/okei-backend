package io.github.okeimind.audit;

import static io.github.okeimind.audit.AuditFixtures.PRODUCTION;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.audit.AuditCatalog.EventType;
import io.github.okeimind.audit.AuditCatalog.Field;
import io.github.okeimind.audit.AuditCatalog.Shape;
import io.github.okeimind.audit.AuditFixtures.Tenant;
import io.github.okeimind.db.MigratedPostgres;
import io.github.okeimind.ops.CapturedLogs;
import io.github.okeimind.privacy.InMemoryKms;
import io.github.okeimind.privacy.InMemorySignerKeyRepository;
import io.github.okeimind.privacy.KeyEnvironment;
import io.github.okeimind.privacy.KeyService;
import io.github.okeimind.privacy.crypto.TrailHmac;
import io.github.okeimind.shared.MutableClock;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Catálogo pela aplicação real e pelo papel de runtime {@code app_api}: cada tipo do catálogo é
 * gravado com o payload válido, em que cada campo pessoal é o HMAC do canário normalizado,
 * calculado pelo serviço de HMAC da trilha; depois, cada canário em cada campo de cada tipo é
 * recusado antes do SQL. Por fim, a varredura de {@code audit_event} (colunas e payload como
 * texto), de {@code audit_chain}, do log e das métricas não acha nenhum canário, em nenhuma das
 * formas.
 */
@Testcontainers
class AuditCatalogIT {

  @Container private static final PostgreSQLContainer POSTGRES = MigratedPostgres.newContainer();

  private static MigratedPostgres database;
  private static AuditApp app;
  private static Tenant tenant;
  private static AuditScope envelope;
  private static AuditScope account;
  private static AuditScope organization;
  private static AuditHmac hmac;
  private static UUID keyRef;
  private static final AuditCanaries CANARIES = new AuditCanaries();
  private static final List<String> LINES = new ArrayList<>();
  private static final Map<String, Long> WRITTEN = new LinkedHashMap<>();
  private static int refused;

  @BeforeAll
  static void exercise() throws SQLException {
    database = MigratedPostgres.migrate(POSTGRES);
    tenant = AuditFixtures.account(database, AuditFixtures.organization(database), PRODUCTION);
    app = AuditApp.start(POSTGRES, database, "app_api", 2);
    envelope = AuditScope.envelope(AuditFixtures.envelope(database, tenant));
    account = AuditScope.account(tenant.accountId());
    organization = AuditScope.organization(tenant.organizationId());
    app.startChain(tenant.account(), envelope);
    app.startChain(tenant.account(), account);
    app.startChain(tenant.org(), organization);

    MutableClock clock = new MutableClock(Instant.parse("2026-12-12T09:00:00Z"), ZoneOffset.UTC);
    KeyService keys = new KeyService(new InMemorySignerKeyRepository(), new InMemoryKms(), clock);
    keyRef = keys.create(tenant.accountId(), KeyEnvironment.PRODUCTION);
    hmac = new AuditHmac(new TrailHmac(keys));

    try (CapturedLogs captured = CapturedLogs.start()) {
      for (EventType type : AuditCatalog.types()) {
        Map<String, Object> data = valid(type);
        app.append(contextOf(type), actorOf(type), scopeOf(type), type.name(), data);
        WRITTEN.merge(type.name(), 1L, Long::sum);
        for (Field field : type.fields().values()) {
          for (String canary : CANARIES.allText()) {
            Map<String, Object> withCanary = new LinkedHashMap<>(data);
            withCanary.put(field.name(), canary);
            refuse(type, withCanary, AuditRejectedException.Reason.INVALID_FIELD);
          }
          if (field.shape() == Shape.ENUM_LIST) {
            for (String canary : CANARIES.allText()) {
              Map<String, Object> withCanary = new LinkedHashMap<>(data);
              withCanary.put(field.name(), List.of(canary));
              refuse(type, withCanary, AuditRejectedException.Reason.INVALID_FIELD);
            }
          }
          if (field.shape() != Shape.COUNT) {
            for (Long canary : CANARIES.numbers.values()) {
              Map<String, Object> withCanary = new LinkedHashMap<>(data);
              withCanary.put(field.name(), canary);
              refuse(type, withCanary, AuditRejectedException.Reason.INVALID_FIELD);
            }
          }
        }
        for (String name : AuditPayloadTest.PLAIN_NAMES) {
          if (type.fields().containsKey(name)) {
            continue;
          }
          Map<String, Object> withPlain = new LinkedHashMap<>(data);
          withPlain.put(name, CANARIES.text.get("email"));
          refuse(type, withPlain, AuditRejectedException.Reason.UNKNOWN_FIELD);
        }
        Map<String, Object> withNul = new LinkedHashMap<>(data);
        withNul.put("note", CANARIES.text.get("refusal text") + "\u0000");
        refuse(type, withNul, AuditRejectedException.Reason.INVALID_EVENT);
      }
      LINES.addAll(captured.lines());
    }
  }

  @AfterAll
  static void stop() {
    if (app != null) {
      app.close();
    }
  }

  private static Map<String, Object> valid(EventType type) {
    return AuditCanaries.validPayload(
        type, field -> hmac.of(keyRef, field.personal(), CANARIES.forField(field.personal())));
  }

  private static AuditScope scopeOf(EventType type) {
    String area = type.name().substring(0, type.name().indexOf('.'));
    return switch (area) {
      case "account", "credential", "subject_request", "panel_user", "support_session" -> account;
      case "organization" -> organization;
      default -> envelope;
    };
  }

  private static io.github.okeimind.tenancy.TenantScope contextOf(EventType type) {
    return scopeOf(type) == organization ? tenant.org() : tenant.account();
  }

  private static AuditActor actorOf(EventType type) {
    return type.automatic()
        ? AuditActor.platform("catalog-check")
        : AuditActor.operator(UUID.fromString("00000000-0000-4000-8000-00000000c0de"));
  }

  private static void refuse(
      EventType type, Map<String, Object> data, AuditRejectedException.Reason reason) {
    assertThatThrownBy(
            () -> app.append(contextOf(type), actorOf(type), scopeOf(type), type.name(), data))
        .as(type.name() + " " + data.keySet())
        .isInstanceOfSatisfying(
            AuditRejectedException.class, e -> assertThat(e.reason()).isEqualTo(reason));
    refused++;
  }

  // Formas de cada canário que a varredura procura

  private static Set<String> forms() {
    Set<String> forms = new LinkedHashSet<>();
    for (Map.Entry<String, String> canary : CANARIES.text.entrySet()) {
      String value = canary.getValue();
      forms.add(value);
      forms.add(value.toLowerCase());
      forms.add(URLEncoder.encode(value, StandardCharsets.UTF_8));
      forms.add(Base64.getEncoder().encodeToString(value.getBytes(StandardCharsets.UTF_8)));
    }
    for (PersonalField field : PersonalField.values()) {
      forms.add(field.normalize(CANARIES.forField(field)));
    }
    forms.add(PersonalField.CPF.normalize(CANARIES.text.get("formatted cpf")));
    forms.add(PersonalField.IP.normalize(CANARIES.text.get("ipv6")));
    CANARIES.numbers.values().forEach(number -> forms.add(Long.toString(number)));
    forms.add(CANARIES.text.get("phone").substring(3));
    return forms;
  }

  private static List<String> found(String output) {
    return forms().stream().filter(output::contains).toList();
  }

  private static String tableAsText(String table) throws SQLException {
    StringBuilder text = new StringBuilder();
    try (Connection admin = database.admin();
        Statement statement = admin.createStatement();
        var rows = statement.executeQuery("SELECT t::text FROM " + table + " t")) {
      while (rows.next()) {
        text.append(rows.getString(1)).append('\n');
      }
    }
    return text.toString();
  }

  // Testes

  @Test
  void everyTypeOfTheCatalogWasWrittenAndEveryCanaryRefused() throws SQLException {
    assertThat(WRITTEN.keySet()).containsExactlyInAnyOrderElementsOf(AuditPayloadTest.ALL_TYPES);
    assertThat(refused).isGreaterThan(1000);
    try (Connection admin = database.admin();
        Statement statement = admin.createStatement();
        var rows =
            statement.executeQuery(
                "SELECT count(*), count(DISTINCT event_type) FROM public.audit_event")) {
      rows.next();
      assertThat(rows.getLong(1)).isEqualTo(AuditPayloadTest.ALL_TYPES.size());
      assertThat(rows.getLong(2)).isEqualTo(AuditPayloadTest.ALL_TYPES.size());
    }
  }

  /** Os HMACs gravados são os do serviço de HMAC sobre o canário normalizado. */
  @Test
  void personalFieldsAreStoredAsTheHmacOfTheNormalizedValue() throws SQLException {
    String events = tableAsText("public.audit_event");
    for (PersonalField field : PersonalField.values()) {
      String expected = hmac.of(keyRef, field, CANARIES.forField(field));
      assertThat(expected).matches("[0-9a-f]{64}");
      assertThat(events).as(field.name()).contains(expected);
    }
    assertThat(hmac.of(keyRef, PersonalField.EMAIL, " " + CANARIES.text.get("email").toUpperCase()))
        .isEqualTo(hmac.of(keyRef, PersonalField.EMAIL, CANARIES.text.get("email")));
    assertThat(hmac.of(keyRef, PersonalField.CPF, CANARIES.text.get("formatted cpf")))
        .isEqualTo(hmac.of(keyRef, PersonalField.CPF, CANARIES.text.get("cpf")));
  }

  @Test
  void trailTablesHaveNoCanaryInAnyForm() throws SQLException {
    assertThat(found(tableAsText("public.audit_event"))).as("audit_event").isEmpty();
    assertThat(found(tableAsText("public.audit_chain"))).as("audit_chain").isEmpty();
  }

  @Test
  void logHasNoCanaryAndTheRefusalsCarryOnlyTypeReasonAndScope() {
    assertThat(LINES).isNotEmpty();
    assertThat(found(String.join("\n", LINES))).as("log").isEmpty();
    assertThat(String.join("\n", LINES))
        .contains("reason=INVALID_FIELD", "reason=UNKNOWN_FIELD", "reason=INVALID_EVENT");
  }

  @Test
  void metricsHaveNoCanary() {
    MeterRegistry registry = app.context().getBeanProvider(MeterRegistry.class).getIfAvailable();
    StringBuilder text = new StringBuilder();
    if (registry != null) {
      for (Meter meter : registry.getMeters()) {
        text.append(meter.getId()).append(' ');
        meter.measure().forEach(measurement -> text.append(measurement).append(' '));
      }
    }
    assertThat(found(text.toString())).as("metrics").isEmpty();
  }
}
