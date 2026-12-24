package io.github.okeimind.audit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.audit.AuditCatalog.EventType;
import io.github.okeimind.audit.AuditCatalog.Field;
import io.github.okeimind.audit.AuditCatalog.Shape;
import io.github.okeimind.audit.AuditRejectedException.Reason;
import io.github.okeimind.audit.internal.AuditChainRepository;
import io.github.okeimind.audit.internal.ChainWriter;
import io.github.okeimind.audit.internal.JdbcAuditTrail;
import io.github.okeimind.tenancy.TenantContext;
import io.github.okeimind.tenancy.TenantScope;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionCallback;

/**
 * Catálogo de eventos sem banco: os nomes e as marcações por lista fixa, a forma de cada campo, a
 * recusa de campo pessoal em claro com canários em cada campo de cada tipo, a recusa de campo
 * desconhecido, de tipo desconhecido, do caractere nulo, de surrogate isolado e de inteiro fora de
 * ±(2^53 - 1), e a normalização antes do HMAC. O {@code append} real roda sobre um escritor que só
 * registra a chamada: toda recusa acontece antes dele, e portanto antes de qualquer SQL.
 */
class AuditPayloadTest {

  /** Todos os tipos do catálogo, fixos no teste. */
  static final Set<String> ALL_TYPES =
      Set.of(
          "envelope.created",
          "signer.added",
          "envelope.sent",
          "signer.viewed",
          "otp.sent",
          "otp.attempted",
          "otp.blocked",
          "signer.consented",
          "evidence.data_collected",
          "evidence.image_collected",
          "signer.signed",
          "signer.refused",
          "envelope.canceled",
          "signer.contact_updated",
          "signer.link_reissued",
          "signer.reminded",
          "document.downloaded",
          "document.sealed",
          "envelope.expired",
          "envelope.completed",
          "signer.key_destroyed",
          "subject_request.received",
          "subject_request.decided",
          "retention.purged",
          "audit.checkpoint_created",
          "credential.created",
          "credential.rotated",
          "credential.revoked",
          "credential.not_found_summary",
          "credential.usage_summary",
          "account.created",
          "account.updated",
          "account.deactivated",
          "organization.created",
          "organization.deactivated",
          "organization.reactivated",
          "panel_user.signed_in",
          "support_session.opened",
          "support_session.closed");

  /** Tipos marcados como webhook, fixos no teste, nunca lidos do catálogo. */
  static final Set<String> WEBHOOK_TYPES =
      Set.of(
          "envelope.created",
          "signer.viewed",
          "signer.signed",
          "signer.refused",
          "envelope.completed",
          "envelope.canceled",
          "envelope.expired",
          "otp.sent");

  /** Tipos automáticos, os únicos do ator plataforma, fixos no teste. */
  static final Set<String> AUTOMATIC_TYPES =
      Set.of(
          "envelope.expired",
          "document.sealed",
          "envelope.completed",
          "audit.checkpoint_created",
          "retention.purged",
          "signer.key_destroyed",
          "credential.not_found_summary",
          "credential.usage_summary");

  /** Nomes que um chamador descuidado daria a um campo pessoal em claro. */
  static final List<String> PLAIN_NAMES =
      List.of(
          "ip",
          "user_agent",
          "name",
          "email",
          "phone",
          "cpf",
          "birth_date",
          "geo",
          "geolocation",
          "destination",
          "reason",
          "reason_text",
          "note");

  private final RecordingWriter writer = new RecordingWriter();
  private final JdbcAuditTrail trail = new JdbcAuditTrail(writer);
  private final AuditScope scope = AuditScope.envelope(UUID.randomUUID());
  private final AuditActor operator = AuditActor.operator(UUID.randomUUID());
  private final AuditCanaries canaries = new AuditCanaries();

  // Nomes e marcações

  @Test
  void catalogHasTheFixedTypesAndTheReferenceNamesAsConstants() {
    assertThat(AuditCatalog.types())
        .extracting(EventType::name)
        .containsExactlyInAnyOrderElementsOf(ALL_TYPES);
    assertThat(
            List.of(
                AuditEventTypes.CREDENTIAL_CREATED,
                AuditEventTypes.CREDENTIAL_ROTATED,
                AuditEventTypes.CREDENTIAL_REVOKED,
                AuditEventTypes.CREDENTIAL_NOT_FOUND_SUMMARY,
                AuditEventTypes.CREDENTIAL_USAGE_SUMMARY,
                AuditEventTypes.ACCOUNT_CREATED,
                AuditEventTypes.ACCOUNT_UPDATED,
                AuditEventTypes.ACCOUNT_DEACTIVATED,
                AuditEventTypes.ORGANIZATION_CREATED,
                AuditEventTypes.ORGANIZATION_DEACTIVATED,
                AuditEventTypes.ORGANIZATION_REACTIVATED,
                AuditEventTypes.ENVELOPE_CREATED,
                AuditEventTypes.ENVELOPE_CANCELED,
                AuditEventTypes.SIGNER_REMINDED,
                AuditEventTypes.SIGNER_LINK_REISSUED,
                AuditEventTypes.SIGNER_CONTACT_UPDATED,
                AuditEventTypes.SIGNER_KEY_DESTROYED))
        .containsExactly(
            "credential.created",
            "credential.rotated",
            "credential.revoked",
            "credential.not_found_summary",
            "credential.usage_summary",
            "account.created",
            "account.updated",
            "account.deactivated",
            "organization.created",
            "organization.deactivated",
            "organization.reactivated",
            "envelope.created",
            "envelope.canceled",
            "signer.reminded",
            "signer.link_reissued",
            "signer.contact_updated",
            "signer.key_destroyed");
  }

  @Test
  void webhookMarkIsTheFixedListAndNeverAnAccountCredentialOrOrganizationType() {
    assertThat(AuditCatalog.types())
        .filteredOn(EventType::webhook)
        .extracting(EventType::name)
        .containsExactlyInAnyOrderElementsOf(WEBHOOK_TYPES);
    for (String type : ALL_TYPES) {
      assertThat(AuditCatalog.isWebhook(type)).as(type).isEqualTo(WEBHOOK_TYPES.contains(type));
      if (type.startsWith("credential.")
          || type.startsWith("account.")
          || type.startsWith("organization.")) {
        assertThat(AuditCatalog.isWebhook(type)).as(type).isFalse();
      }
    }
    assertThat(WEBHOOK_TYPES)
        .allMatch(
            type -> type.matches("(envelope|signer|document)\\..+") || type.equals("otp.sent"));
    for (String refused :
        List.of(
            "credential.revoked",
            "account.updated",
            "organization.created",
            "otp.attempted",
            "otp.blocked",
            "otp.sent_again",
            "otp.sent.copy",
            "otp.resent",
            "audit.checkpoint_created")) {
      assertThatThrownBy(() -> new EventType(refused, Map.of(), false, true))
          .as(refused)
          .isInstanceOf(IllegalArgumentException.class);
    }
    for (String accepted : List.of("otp.sent", "envelope.anything", "signer.x", "document.y")) {
      assertThat(new EventType(accepted, Map.of(), false, true).webhook()).as(accepted).isTrue();
    }
  }

  @Test
  void automaticMarkIsTheFixedListAndTheOnlyPlaceOfThePlatformActor() {
    assertThat(AuditCatalog.types())
        .filteredOn(EventType::automatic)
        .extracting(EventType::name)
        .containsExactlyInAnyOrderElementsOf(AUTOMATIC_TYPES);
    AuditActor platform = AuditActor.platform("expiration-job");
    for (EventType type : AuditCatalog.types()) {
      Map<String, Object> data = valid(type);
      if (AUTOMATIC_TYPES.contains(type.name())) {
        call(platform, () -> trail.append(scope, type.name(), data));
      } else {
        assertRejected(platform, type.name(), data, Reason.PLATFORM_NOT_AUTOMATIC);
      }
    }
  }

  // Formas

  @Test
  void everyTypeAcceptsItsValidPayloadAndEachRequiredFieldIsRequired() {
    for (EventType type : AuditCatalog.types()) {
      Map<String, Object> data = valid(type);
      call(operator, () -> trail.append(scope, type.name(), data));
      for (Field field : type.fields().values()) {
        Map<String, Object> without = new LinkedHashMap<>(data);
        without.remove(field.name());
        if (field.required()) {
          assertRejected(operator, type.name(), without, Reason.MISSING_FIELD);
        } else {
          call(operator, () -> trail.append(scope, type.name(), without));
        }
      }
    }
    assertThat(writer.calls).isPositive();
  }

  /**
   * Canário de cada dado pessoal em cada campo de cada tipo: a única forma aceita é a do campo. O
   * canário em texto é recusado em todo campo; o numérico, em todo campo que não é contagem, porque
   * uma contagem é um inteiro qualquer. O mesmo canário com um nome de campo pessoal em claro sai
   * como campo desconhecido.
   */
  @Test
  void personalCanaryIsRefusedInEveryFieldOfEveryType() {
    int refused = 0;
    for (EventType type : AuditCatalog.types()) {
      Map<String, Object> data = valid(type);
      for (Field field : type.fields().values()) {
        for (String canary : canaries.allText()) {
          Map<String, Object> withCanary = new LinkedHashMap<>(data);
          withCanary.put(field.name(), canary);
          assertRejected(operator, type.name(), withCanary, Reason.INVALID_FIELD);
          refused++;
        }
        if (field.shape() != Shape.COUNT) {
          for (Long canary : canaries.numbers.values()) {
            Map<String, Object> withCanary = new LinkedHashMap<>(data);
            withCanary.put(field.name(), canary);
            assertRejected(operator, type.name(), withCanary, Reason.INVALID_FIELD);
            refused++;
          }
        }
        if (field.shape() == Shape.ENUM_LIST) {
          for (List<Object> list : canaryLists(field)) {
            Map<String, Object> withCanary = new LinkedHashMap<>(data);
            withCanary.put(field.name(), list);
            assertRejected(operator, type.name(), withCanary, Reason.INVALID_FIELD);
            refused++;
          }
        }
      }
      for (String name : PLAIN_NAMES) {
        if (type.fields().containsKey(name)) {
          continue;
        }
        for (String canary : canaries.allText()) {
          Map<String, Object> withPlain = new LinkedHashMap<>(data);
          withPlain.put(name, canary);
          assertRejected(operator, type.name(), withPlain, Reason.UNKNOWN_FIELD);
        }
      }
    }
    assertThat(refused).isGreaterThan(900);
  }

  @ParameterizedTest(name = "{0}")
  @CsvSource({
    "63 caracteres, 63",
    "65 caracteres, 65",
  })
  void hmacWithAWrongLengthIsRefused(String description, int length) {
    String hmac = AuditCanaries.anyHmac().repeat(2).substring(0, length);
    Map<String, Object> data = Map.of("signer_id", UUID.randomUUID().toString(), "ip_hmac", hmac);
    assertRejected(operator, AuditEventTypes.SIGNER_SIGNED, data, Reason.INVALID_FIELD);
  }

  @Test
  void eachShapeRefusesTheNeighbourForms() {
    Map<String, Object> base = Map.of("signer_id", UUID.randomUUID().toString());
    List<Object> wrongHmacs =
        List.of(
            AuditCanaries.anyHmac().toUpperCase(),
            "g" + AuditCanaries.anyHmac().substring(1),
            1L,
            List.of(AuditCanaries.anyHmac()),
            Map.of("hmac", AuditCanaries.anyHmac()));
    for (Object wrong : wrongHmacs) {
      Map<String, Object> data = new LinkedHashMap<>(base);
      data.put("ip_hmac", wrong);
      assertRejected(operator, AuditEventTypes.SIGNER_SIGNED, data, Reason.INVALID_FIELD);
    }
    for (Object wrong :
        List.of(
            UUID.randomUUID().toString().toUpperCase(),
            UUID.randomUUID().toString().replace("-", ""),
            "{" + UUID.randomUUID() + "}")) {
      assertRejected(
          operator,
          AuditEventTypes.SIGNER_SIGNED,
          Map.of("signer_id", wrong),
          Reason.INVALID_FIELD);
    }
    Map<String, Object> destroyed = valid(AuditCatalog.type("signer.key_destroyed").orElseThrow());
    for (Object wrong :
        List.of(
            "2026-12-12T10:00:00Z",
            "2026-12-12T10:00:00.250+00:00",
            "2026-12-12T10:00:00.2500Z",
            "2026-02-30T10:00:00.000Z",
            "1990-05-17")) {
      Map<String, Object> data = new LinkedHashMap<>(destroyed);
      data.put("destroyed_at", wrong);
      assertRejected(operator, AuditEventTypes.SIGNER_KEY_DESTROYED, data, Reason.INVALID_FIELD);
    }
    Map<String, Object> reason = new LinkedHashMap<>(destroyed);
    reason.put("reason", "titular");
    assertRejected(operator, AuditEventTypes.SIGNER_KEY_DESTROYED, reason, Reason.INVALID_FIELD);
    Map<String, Object> consented =
        valid(AuditCatalog.type(AuditEventTypes.SIGNER_CONSENTED).orElseThrow());
    for (Object wrong : List.of("2026-12-01", "3", "v0", "V3", "v3.1.2.4")) {
      Map<String, Object> data = new LinkedHashMap<>(consented);
      data.put("consent_version", wrong);
      assertRejected(operator, AuditEventTypes.SIGNER_CONSENTED, data, Reason.INVALID_FIELD);
    }
    Map<String, Object> summary =
        valid(AuditCatalog.type(AuditEventTypes.CREDENTIAL_NOT_FOUND_SUMMARY).orElseThrow());
    for (Object wrong : List.of(-1L, 1.5, "7", true)) {
      Map<String, Object> data = new LinkedHashMap<>(summary);
      data.put("not_found_count", wrong);
      assertRejected(
          operator, AuditEventTypes.CREDENTIAL_NOT_FOUND_SUMMARY, data, Reason.INVALID_FIELD);
    }
  }

  @Test
  void unknownTypeIsRefusedEvenWithAnEmptyPayload() {
    for (String type : List.of("signer.teleported", "envelope.updated", "organization.updated")) {
      assertRejected(operator, type, Map.of(), Reason.UNKNOWN_TYPE);
    }
  }

  // Caractere nulo, surrogate e inteiro fora da faixa

  @Test
  void nulSurrogateAndUnsafeIntegerAreRefusedAtAnyLevelBeforeTheWriter() {
    String hmac = AuditCanaries.anyHmac();
    List<Map<String, ?>> invalid =
        List.of(
            Map.of("signer_id", UUID.randomUUID() + "\u0000"),
            Map.of("ip_hmac\u0000", hmac),
            Map.of("nested", Map.of("deep", "\u0000")),
            Map.of("nested", List.of(Map.of("key\u0000", 1L))),
            Map.of("signer_id", "\uD800" + UUID.randomUUID()),
            Map.of("ip\uDC00", hmac),
            Map.of("nested", List.of("\uDBFF")),
            Map.of("count", 9_007_199_254_740_992L),
            Map.of("count", -9_007_199_254_740_992L),
            Map.of("nested", List.of(Long.MAX_VALUE)));
    for (Map<String, ?> data : invalid) {
      assertRejected(operator, AuditEventTypes.SIGNER_SIGNED, data, Reason.INVALID_EVENT);
    }
    Map<String, Object> largest =
        new LinkedHashMap<>(
            valid(AuditCatalog.type(AuditEventTypes.CREDENTIAL_NOT_FOUND_SUMMARY).orElseThrow()));
    largest.put("not_found_count", 9_007_199_254_740_991L);
    AuditActor platform = AuditActor.platform("credential-summary");
    call(
        platform, () -> trail.append(scope, AuditEventTypes.CREDENTIAL_NOT_FOUND_SUMMARY, largest));
  }

  /**
   * Um mapa fundo demais montado em código sai como evento inválido, e não como {@code
   * StackOverflowError}: a conferência dos limites de leitura vem antes da canonicalização.
   */
  @Test
  void payloadDeeperThanTheReadLimitIsRefusedWithoutAStackOverflow() throws Exception {
    Map<String, Object> deep = Map.of("leaf", 1L);
    for (int i = 0; i < 20_000; i++) {
      deep = Map.of("n", deep);
    }
    Map<String, Object> payload = deep;
    Throwable[] failure = new Throwable[1];
    Thread thread =
        new Thread(
            null,
            () -> {
              try {
                ActorContext.run(
                    operator, () -> trail.append(scope, AuditEventTypes.SIGNER_SIGNED, payload));
              } catch (Throwable e) {
                failure[0] = e;
              }
            },
            "deep-payload",
            512 * 1024);
    thread.start();
    thread.join();
    assertThat(failure[0])
        .isInstanceOfSatisfying(
            AuditRejectedException.class,
            e -> assertThat(e.reason()).isEqualTo(Reason.INVALID_EVENT));
    assertThat(writer.calls).isZero();
  }

  // Normalização antes do HMAC

  @ParameterizedTest(name = "{0}: {1}")
  @CsvSource(
      delimiter = '|',
      value = {
        "EMAIL | '  Ana.Silva@Example.COM ' | ana.silva@example.com",
        "EMAIL | 'Jose\u0301@example.com' | jos\u00e9@example.com",
        "PHONE | '+55 (71) 99999-0000' | +5571999990000",
        "PHONE | '+55.71.99999.0000' | +5571999990000",
        "CONTACT | '+55 71 99999-0000' | +5571999990000",
        "CONTACT | ' Ana@Example.com' | ana@example.com",
        "CPF | '123.456.789-09' | 12345678909",
        "CPF | ' 12345678909 ' | 12345678909",
        "BIRTH_DATE | ' 1990-05-17 ' | 1990-05-17",
        "IP | ' 203.0.113.7 ' | 203.0.113.7",
        "IP | '2001:DB8::1' | 2001:db8:0:0:0:0:0:1",
        "IP | '2001:db8:0:0:0:0:0:1' | 2001:db8:0:0:0:0:0:1",
        "GEOLOCATION | '-12.9714,-38.5014' | -12.971400,-38.501400",
        "GEOLOCATION | ' -12.97140049 , -38.5 ' | -12.971400,-38.500000",
        "NAME | '  Maria   da  Silva ' | maria da silva",
        "NAME | 'Joa\u0303o' | jo\u00e3o",
        "USER_AGENT | ' Mozilla/5.0 (X11) ' | Mozilla/5.0 (X11)",
        "FREE_TEXT | ' Nao concordo  ' | Nao concordo",
      })
  void normalizationGivesOneFormPerValue(PersonalField field, String raw, String normalized) {
    assertThat(field.normalize(raw)).isEqualTo(normalized);
  }

  @ParameterizedTest(name = "{0}: {1}")
  @CsvSource(
      delimiter = '|',
      value = {
        "EMAIL | sem-arroba.example.com",
        "EMAIL | 'a@b@example.com'",
        "PHONE | 71999990000",
        "PHONE | +55",
        "CPF | 1234567890",
        "CPF | 123456789012",
        "BIRTH_DATE | 17/05/1990",
        "BIRTH_DATE | 1990-02-30",
        "IP | example.com",
        "IP | 'fe80::1%eth0'",
        "IP | 203.0.113",
        "IP | 0x7f.1",
        "IP | 203.0.113.7.1",
        "GEOLOCATION | '91,10'",
        "GEOLOCATION | '10'",
        "NAME | '   '",
        "FREE_TEXT | ''",
      })
  void valueOutsideTheFormOfTheFieldIsRefusedWithoutTheValue(PersonalField field, String raw) {
    assertThatThrownBy(() -> field.normalize(raw))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("value does not have the form of the personal field");
  }

  @Test
  void everyHmacFieldOfTheCatalogDeclaresItsNormalization() {
    for (EventType type : AuditCatalog.types()) {
      for (Field field : type.fields().values()) {
        assertThat(field.shape() == Shape.HMAC)
            .as(type.name() + " " + field.name())
            .isEqualTo(field.personal() != null);
        if (field.shape() == Shape.HMAC) {
          assertThat(field.name()).endsWith("_hmac");
        }
      }
    }
  }

  /**
   * Listas que a forma {@code ENUM_LIST} recusa: cada canário como item, sozinho e depois de um
   * item válido; lista vazia, aninhada, com nulo, com repetição e maior que a lista fixa.
   */
  List<List<Object>> canaryLists(Field field) {
    String first = new java.util.TreeSet<>(field.values()).first();
    List<List<Object>> lists = new java.util.ArrayList<>();
    for (String canary : canaries.allText()) {
      lists.add(List.of(canary));
      lists.add(List.of(first, canary));
    }
    for (Long canary : canaries.numbers.values()) {
      lists.add(List.of(first, canary));
    }
    lists.add(List.of());
    lists.add(List.of(List.of(first)));
    lists.add(java.util.Arrays.asList(first, null));
    lists.add(List.of(first, first));
    lists.add(List.of(first.toUpperCase()));
    lists.add(List.of(Map.of(first, first)));
    List<Object> tooMany = new java.util.ArrayList<>(field.values());
    tooMany.add(first);
    lists.add(tooMany);
    return lists;
  }

  @Test
  void listShapesAcceptOnlyDistinctItemsOfTheirClosedList() {
    Map<String, Object> created =
        new LinkedHashMap<>(
            valid(AuditCatalog.type(AuditEventTypes.CREDENTIAL_CREATED).orElseThrow()));
    created.put("scopes", List.of("envelopes:read", "envelopes:write", "usage:read"));
    call(operator, () -> trail.append(scope, AuditEventTypes.CREDENTIAL_CREATED, created));
    Map<String, Object> updated = new LinkedHashMap<>();
    updated.put(
        "changed_fields",
        List.of(
            "name",
            "document_retention_years",
            "image_retention_days",
            "requires_unique_external_reference",
            "requires_geolocation",
            "otp_moment",
            "rate_limit_per_minute"));
    call(operator, () -> trail.append(scope, AuditEventTypes.ACCOUNT_UPDATED, updated));
    for (Object wrong :
        List.of(
            "envelopes:read",
            List.of("envelopes:admin"),
            List.of("ENVELOPES:READ"),
            List.of("envelopes:read "),
            List.of("envelopes:read", "envelopes:read"))) {
      Map<String, Object> data = new LinkedHashMap<>(created);
      data.put("scopes", wrong);
      assertRejected(operator, AuditEventTypes.CREDENTIAL_CREATED, data, Reason.INVALID_FIELD);
    }
    assertRejected(operator, AuditEventTypes.ACCOUNT_UPDATED, Map.of(), Reason.MISSING_FIELD);
    assertRejected(
        operator,
        AuditEventTypes.ACCOUNT_UPDATED,
        Map.of("changed_fields", List.of("email")),
        Reason.INVALID_FIELD);
  }

  // Cópia antes da conferência

  @SuppressWarnings("unchecked")
  private Map<String, Object> written() {
    return (Map<String, Object>) writer.lastData;
  }

  /**
   * Um mapa que muda entre as leituras não atravessa a conferência: o {@code append} confere e
   * grava a mesma cópia profunda, feita numa leitura só. O escritor recebe o que foi conferido,
   * imutável, e mudar a lista original depois do {@code append} não muda o que ele recebeu.
   */
  @Test
  @SuppressWarnings("unchecked")
  void appendChecksAndWritesOneDeepCopyOfTheData() {
    String signer = UUID.randomUUID().toString();
    String email = canaries.text.get("email");
    Map<String, Object> shifting =
        new java.util.AbstractMap<>() {
          private int reads;

          @Override
          public Set<Map.Entry<String, Object>> entrySet() {
            reads++;
            Map<String, Object> view = new LinkedHashMap<>();
            view.put("signer_id", signer);
            if (reads > 1) {
              view.put("email", email);
            }
            return view.entrySet();
          }
        };
    call(operator, () -> trail.append(scope, AuditEventTypes.SIGNER_SIGNED, shifting));
    assertThat(writer.lastData).containsOnlyKeys("signer_id");
    assertThat(writer.lastData.toString()).doesNotContain(email);
    assertThatThrownBy(() -> written().put("email", email))
        .isInstanceOf(UnsupportedOperationException.class);

    List<Object> scopes = new java.util.ArrayList<>(List.of("envelopes:read"));
    Map<String, Object> created =
        new LinkedHashMap<>(
            valid(AuditCatalog.type(AuditEventTypes.CREDENTIAL_CREATED).orElseThrow()));
    created.put("scopes", scopes);
    call(operator, () -> trail.append(scope, AuditEventTypes.CREDENTIAL_CREATED, created));
    scopes.add(email);
    created.put("email", email);
    assertThat(writer.lastData.get("scopes")).isEqualTo(List.of("envelopes:read"));
    assertThat(writer.lastData).doesNotContainKey("email");
    assertThatThrownBy(() -> ((List<Object>) writer.lastData.get("scopes")).add(email))
        .isInstanceOf(UnsupportedOperationException.class);
  }

  // Apoio

  private static Map<String, Object> valid(EventType type) {
    return AuditCanaries.validPayload(type, field -> AuditCanaries.anyHmac());
  }

  private void call(AuditActor actor, Supplier<AppendedEvent> append) {
    ActorContext.call(actor, append);
  }

  private void assertRejected(AuditActor actor, String type, Map<String, ?> data, Reason reason) {
    int before = writer.calls;
    assertThatThrownBy(() -> ActorContext.call(actor, () -> trail.append(scope, type, data)))
        .as(type + " " + data.keySet())
        .isInstanceOfSatisfying(
            AuditRejectedException.class, e -> assertThat(e.reason()).isEqualTo(reason));
    assertThat(writer.calls).as("writer reached").isEqualTo(before);
  }

  /** Escritor que só conta as chamadas: o teste não tem banco. */
  static final class RecordingWriter extends ChainWriter {

    int calls;
    Map<String, ? extends @Nullable Object> lastData = Map.of();

    RecordingWriter() {
      super(
          new AuditChainRepository(new SimpleDriverDataSource()),
          new NoTenantContext(),
          Clock.systemUTC());
    }

    @Override
    public AppendedEvent append(
        AuditScope scope,
        String type,
        Map<String, ? extends @Nullable Object> data,
        AuditActor actor) {
      calls++;
      lastData = data;
      return new AppendedEvent("production", scope, calls, "0".repeat(64), type);
    }
  }

  /** Contexto de tenant que o escritor de teste nunca chama. */
  static final class NoTenantContext implements TenantContext {

    @Override
    public <T extends @Nullable Object> T call(TenantScope scope, TransactionCallback<T> work) {
      throw new UnsupportedOperationException();
    }

    @Override
    public <T extends @Nullable Object> T call(
        TenantScope scope, TransactionDefinition transaction, TransactionCallback<T> work) {
      throw new UnsupportedOperationException();
    }

    @Override
    public TenantScope currentScope() {
      throw new UnsupportedOperationException();
    }

    @Override
    public <T extends @Nullable Object> T switchScope(
        TenantScope scope, java.util.function.Supplier<T> work) {
      throw new UnsupportedOperationException("the scope switch is only for the ops tool");
    }
  }
}
