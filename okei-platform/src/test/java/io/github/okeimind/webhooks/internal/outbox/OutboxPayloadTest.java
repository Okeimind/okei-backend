package io.github.okeimind.webhooks.internal.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.audit.AppendedEvent;
import io.github.okeimind.audit.AuditCatalog;
import io.github.okeimind.audit.AuditScope;
import io.github.okeimind.shared.Jcs;
import io.github.okeimind.webhooks.OutboxEvent;
import io.github.okeimind.webhooks.OutboxOutsideTransactionException;
import io.github.okeimind.webhooks.OutboxPayload;
import io.github.okeimind.webhooks.OutboxRejectedException;
import io.github.okeimind.webhooks.OutboxRejectedException.Reason;
import io.github.okeimind.webhooks.OutboxWriter;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Payload do outbox pelo escritor real, sem banco: a lista de campos de cada tipo de webhook, fixa
 * aqui; a recusa tipada de tipo fora da lista, de campo fora do tipo, de campo ausente e de valor
 * fora da forma, antes de gravar; e canários de dado pessoal que nunca chegam ao payload.
 */
class OutboxPayloadTest {

  /** Campos de tipo de cada tipo de webhook, além dos quatro que o escritor acrescenta. */
  static final Map<String, List<String>> FIELDS = fields();

  /** Status de cada tipo, quando o tipo tem status. */
  static final Map<String, String> STATUS =
      Map.of(
          "envelope.created", "in_progress",
          "signer.viewed", "viewed",
          "signer.signed", "signed",
          "signer.refused", "refused",
          "envelope.canceled", "canceled",
          "envelope.expired", "expired",
          "envelope.completed", "completed");

  /** Campos que o escritor acrescenta a todo payload. */
  static final List<String> COMMON = List.of("event_id", "type", "envelope_id", "account_id");

  private static final SecureRandom RANDOM = new SecureRandom();

  private static Map<String, List<String>> fields() {
    Map<String, List<String>> fields = new LinkedHashMap<>();
    String envelope = "external_reference";
    String signer = "signer_external_reference";
    fields.put("envelope.created", List.of("status", envelope));
    fields.put("signer.viewed", List.of("signer_id", "status", signer, envelope));
    fields.put("otp.sent", List.of("signer_id", "channel", "masked_destination", signer, envelope));
    fields.put("signer.signed", List.of("signer_id", "status", signer, envelope));
    fields.put("signer.refused", List.of("signer_id", "status", signer, envelope));
    fields.put("envelope.canceled", List.of("status", envelope));
    fields.put("envelope.expired", List.of("status", envelope));
    fields.put("envelope.completed", List.of("status", envelope));
    return fields;
  }

  private static final UUID SIGNER = UUID.randomUUID();

  /**
   * Referências do integrador, geradas a cada execução, com aspas, barra invertida, acento, um
   * caractere de 4 bytes, um caractere de controle escapado no JSON e espaço e tabulação nas
   * pontas.
   */
  private static final String REFERENCE =
      " \tref \"env\" \\ ação \uD834\uDD1E \t " + UUID.randomUUID() + "\t ";

  private static final String SIGNER_REFERENCE = " \tref signatário " + UUID.randomUUID() + "\t ";

  private static OutboxPayload valid(String type) {
    OutboxPayload payload = OutboxPayload.empty();
    for (String field : FIELDS.get(type)) {
      payload =
          switch (field) {
            case "signer_id" -> payload.signer(SIGNER);
            case "status" -> payload.status(STATUS.get(type));
            case "channel" -> payload.channel("sms");
            case "masked_destination" -> payload.maskedDestination("+55 ** *****-1234");
            case "external_reference" -> payload.envelopeReference(REFERENCE);
            case "signer_external_reference" -> payload.signerReference(SIGNER_REFERENCE);
            default -> throw new IllegalStateException(field);
          };
    }
    return payload;
  }

  private static AppendedEvent appended(RecordingRows rows, String type) {
    return new AppendedEvent(
        rows.tenant.environment(), AuditScope.envelope(UUID.randomUUID()), 7, "0".repeat(64), type);
  }

  private static Reason refusal(RecordingRows rows, AppendedEvent event, OutboxPayload payload) {
    try {
      RecordingRows.inTransaction(() -> rows.writer.outbox(event, payload));
    } catch (OutboxRejectedException e) {
      assertThat(e).hasNoCause();
      return e.reason();
    }
    throw new AssertionError("the outbox write was accepted");
  }

  @Test
  void theWriterHasAListForExactlyTheWebhookTypesOfTheCatalog() {
    assertThat(OutboxFields.types()).containsExactlyInAnyOrderElementsOf(FIELDS.keySet());
    assertThat(
            AuditCatalog.types().stream()
                .filter(AuditCatalog.EventType::webhook)
                .map(AuditCatalog.EventType::name))
        .containsExactlyInAnyOrderElementsOf(FIELDS.keySet());
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("types")
  void eachWebhookTypeWritesExactlyItsFieldsAndTheCommonOnes(String type) {
    RecordingRows rows = RecordingRows.forAccount("production");
    AppendedEvent event = appended(rows, type);
    OutboxEvent written = RecordingRows.inTransaction(() -> rows.writer.outbox(event, valid(type)));

    assertThat(rows.rows).hasSize(1);
    OutboxRepository.Row row = rows.rows.getFirst();
    assertThat(row.sequence()).isEqualTo(event.seq()).isEqualTo(written.sequence());
    assertThat(row.type()).isEqualTo(type);
    assertThat(row.envelopeId()).isEqualTo(event.scope().id());
    assertThat(row.accountId()).isEqualTo(rows.tenant.accountId());
    assertThat(row.organizationId()).isEqualTo(rows.tenant.organizationId());
    assertThat(row.environment()).isEqualTo("production");
    assertThat(row.eventId().version()).isEqualTo(7);
    assertThat(row.createdAt())
        .isEqualTo(RecordingRows.NOW.truncatedTo(java.time.temporal.ChronoUnit.MICROS));
    @SuppressWarnings("unchecked")
    Map<String, Object> payload = (Map<String, Object>) Jcs.parse(row.payload());
    List<String> expected = new ArrayList<>(COMMON);
    expected.addAll(FIELDS.get(type));
    assertThat(payload.keySet()).containsExactlyInAnyOrderElementsOf(expected);
    assertThat(payload)
        .containsEntry("event_id", row.eventId().toString())
        .containsEntry("type", type)
        .containsEntry("envelope_id", row.envelopeId().toString())
        .containsEntry("account_id", row.accountId().toString())
        .containsEntry("external_reference", REFERENCE);
    if (FIELDS.get(type).contains("signer_id")) {
      assertThat(payload).containsEntry("signer_external_reference", SIGNER_REFERENCE);
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("types")
  void referencesWithoutAValueAreWrittenAsNull(String type) {
    RecordingRows rows = RecordingRows.forAccount("production");
    OutboxPayload payload = valid(type).envelopeReference(null);
    if (FIELDS.get(type).contains("signer_id")) {
      payload = payload.signerReference(null);
    }
    OutboxPayload withoutValues = payload;
    RecordingRows.inTransaction(() -> rows.writer.outbox(appended(rows, type), withoutValues));
    @SuppressWarnings("unchecked")
    Map<String, Object> written = (Map<String, Object>) Jcs.parse(rows.rows.getFirst().payload());
    assertThat(written).containsKey("external_reference");
    assertThat(written.get("external_reference")).isNull();
    if (FIELDS.get(type).contains("signer_id")) {
      assertThat(written).containsKey("signer_external_reference");
      assertThat(written.get("signer_external_reference")).isNull();
    }
  }

  @Test
  void referenceThatIsNotWellFormedTextIsRefused() {
    RecordingRows rows = RecordingRows.forAccount("production");
    assertThat(
            refusal(
                rows,
                appended(rows, "envelope.created"),
                valid("envelope.created").envelopeReference("ref \uD834 solta")))
        .isEqualTo(Reason.INVALID_FIELD);
    assertThat(
            refusal(
                rows,
                appended(rows, "signer.signed"),
                valid("signer.signed").signerReference("\uDD1E ref")))
        .isEqualTo(Reason.INVALID_FIELD);
    assertThat(rows.rows).isEmpty();
  }

  static Stream<String> types() {
    return FIELDS.keySet().stream();
  }

  static Stream<String> typesWithoutTheMark() {
    return AuditCatalog.types().stream()
        .map(AuditCatalog.EventType::name)
        .filter(name -> !FIELDS.containsKey(name));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("typesWithoutTheMark")
  void everyOtherCatalogTypeIsRefusedBeforeWriting(String type) {
    RecordingRows rows = RecordingRows.forAccount("production");
    assertThat(refusal(rows, appended(rows, type), OutboxPayload.empty().status("in_progress")))
        .isEqualTo(Reason.NOT_WEBHOOK_TYPE);
    assertThat(rows.rows).isEmpty();
  }

  static Stream<Arguments> wrongFields() {
    List<Arguments> cases = new ArrayList<>();
    for (String type : FIELDS.keySet()) {
      for (String field : FIELDS.get(type)) {
        Map<String, @Nullable String> without = new LinkedHashMap<>(valid(type).fields());
        without.remove(field);
        cases.add(Arguments.of(type, "sem " + field, rebuild(without), Reason.MISSING_FIELD));
      }
      for (String extra :
          List.of(
              "signer_id",
              "status",
              "channel",
              "masked_destination",
              "signer_external_reference")) {
        if (!FIELDS.get(type).contains(extra)) {
          Map<String, @Nullable String> with = new LinkedHashMap<>(valid(type).fields());
          with.put(extra, valueOf(extra, type));
          cases.add(Arguments.of(type, "com " + extra, rebuild(with), Reason.UNKNOWN_FIELD));
        }
      }
      if (FIELDS.get(type).contains("status")) {
        String other = STATUS.get(type).equals("canceled") ? "completed" : "canceled";
        cases.add(
            Arguments.of(
                type, "status de outro tipo", valid(type).status(other), Reason.INVALID_FIELD));
      }
    }
    cases.add(
        Arguments.of(
            "otp.sent",
            "canal fora da lista",
            valid("otp.sent").channel("fax"),
            Reason.INVALID_FIELD));
    cases.add(
        Arguments.of(
            "otp.sent",
            "destino em claro",
            valid("otp.sent").maskedDestination("pessoa@example.com"),
            Reason.INVALID_FIELD));
    cases.add(
        Arguments.of(
            "otp.sent",
            "destino com espaço na ponta",
            valid("otp.sent").maskedDestination(" c***@example.com"),
            Reason.INVALID_FIELD));
    return cases.stream();
  }

  private static String valueOf(String field, String type) {
    return switch (field) {
      case "signer_id" -> SIGNER.toString();
      case "status" -> "in_progress";
      case "channel" -> "email";
      case "signer_external_reference" -> SIGNER_REFERENCE;
      default -> "c***@example.com";
    };
  }

  /** Payload com os campos dados, montado só pelos métodos públicos. */
  private static OutboxPayload rebuild(Map<String, @Nullable String> fields) {
    OutboxPayload payload = OutboxPayload.empty();
    for (Map.Entry<String, @Nullable String> field : fields.entrySet()) {
      String value = field.getValue();
      payload =
          switch (field.getKey()) {
            case "external_reference" -> payload.envelopeReference(value);
            case "signer_external_reference" -> payload.signerReference(value);
            case "signer_id" -> payload.signer(UUID.fromString(String.valueOf(value)));
            case "status" -> payload.status(String.valueOf(value));
            case "channel" -> payload.channel(String.valueOf(value));
            default -> payload.maskedDestination(String.valueOf(value));
          };
    }
    return payload;
  }

  @ParameterizedTest(name = "{0} {1}")
  @MethodSource("wrongFields")
  void fieldOutsideTheListMissingOrOutOfShapeIsRefusedBeforeWriting(
      String type, String description, OutboxPayload payload, Reason reason) {
    RecordingRows rows = RecordingRows.forAccount("sandbox");
    assertThat(refusal(rows, appended(rows, type), payload)).isEqualTo(reason);
    assertThat(rows.rows).isEmpty();
  }

  @Test
  void eventOutsideTheEnvelopeScopeIsRefused() {
    RecordingRows rows = RecordingRows.forAccount("production");
    AppendedEvent account =
        new AppendedEvent(
            "production",
            AuditScope.account(rows.tenant.accountId()),
            3,
            "0".repeat(64),
            "envelope.created");
    assertThat(refusal(rows, account, valid("envelope.created")))
        .isEqualTo(Reason.NOT_ENVELOPE_SCOPE);
    assertThat(rows.rows).isEmpty();
  }

  @Test
  void eventOfAnotherEnvironmentOrAnOrganizationScopeIsRefused() {
    RecordingRows sandbox = RecordingRows.forAccount("sandbox");
    AppendedEvent production =
        new AppendedEvent(
            "production",
            AuditScope.envelope(UUID.randomUUID()),
            3,
            "0".repeat(64),
            "envelope.created");
    assertThat(refusal(sandbox, production, valid("envelope.created")))
        .isEqualTo(Reason.SCOPE_MISMATCH);

    RecordingRows organization =
        new RecordingRows(
            io.github.okeimind.tenancy.TenantScope.org("production", UUID.randomUUID()));
    assertThat(refusal(organization, production, valid("envelope.created")))
        .isEqualTo(Reason.SCOPE_MISMATCH);
    assertThat(sandbox.rows).isEmpty();
    assertThat(organization.rows).isEmpty();
  }

  @Test
  void writerWithoutATransactionIsRefusedBeforeWriting() {
    RecordingRows rows = RecordingRows.forAccount("production");
    assertThatThrownBy(
            () -> rows.writer.outbox(appended(rows, "envelope.created"), valid("envelope.created")))
        .isInstanceOf(OutboxOutsideTransactionException.class)
        .hasNoCause();
    assertThat(rows.rows).isEmpty();
  }

  @Test
  void canariesInEveryFieldNeverReachThePayload() {
    List<String> canaries = canaries();
    for (String canary : canaries) {
      for (String type : FIELDS.keySet()) {
        for (String field : FIELDS.get(type)) {
          // O id tem forma de uuid, e a referência é o texto do integrador, que sai como veio.
          if (field.equals("signer_id") || field.endsWith("external_reference")) {
            continue;
          }
          Map<String, @Nullable String> fields = new LinkedHashMap<>(valid(type).fields());
          fields.put(field, canary);
          RecordingRows rows = RecordingRows.forAccount("production");
          assertThat(refusal(rows, appended(rows, type), rebuild(fields)))
              .as(type + " " + field)
              .isEqualTo(Reason.INVALID_FIELD);
          assertThat(rows.rows).isEmpty();
        }
      }
      RecordingRows rows = RecordingRows.forAccount("production");
      assertThat(
              refusal(
                  rows,
                  appended(rows, "envelope.created"),
                  valid("envelope.created").maskedDestination(canary)))
          .isEqualTo(Reason.UNKNOWN_FIELD);
    }
    RecordingRows rows = RecordingRows.forAccount("production");
    for (String type : FIELDS.keySet()) {
      RecordingRows.inTransaction(() -> rows.writer.outbox(appended(rows, type), valid(type)));
    }
    String table = rows.rows.toString();
    for (String canary : canaries) {
      assertThat(table).doesNotContain(canary);
    }
  }

  /** Nome, e-mail, telefone, CPF, link de assinatura, token, hash de token, chave de API e OTP. */
  static List<String> canaries() {
    String tag = Integer.toString(10_000 + RANDOM.nextInt(90_000));
    String token = hex(32);
    return List.of(
        "Canario Teste" + tag,
        "canario" + tag + "@example.com",
        "+55719" + digits(8),
        digits(11),
        "https://sign.example.test/s/" + token,
        token,
        hex(32),
        "okei_test_" + hex(24),
        digits(6));
  }

  @Test
  void theWriterTakesOnlyTheAppendResultAndThePayload() {
    Method[] methods = OutboxWriter.class.getDeclaredMethods();
    assertThat(methods).hasSize(1);
    assertThat(methods[0].getName()).isEqualTo("outbox");
    assertThat(methods[0].getParameterTypes())
        .containsExactly(AppendedEvent.class, OutboxPayload.class);
  }

  @Test
  void thePayloadBuilderTakesOnlyIdsAndTexts() {
    Set<Class<?>> allowed = Set.of(String.class, UUID.class);
    Arrays.stream(OutboxPayload.class.getDeclaredMethods())
        .filter(method -> Modifier.isPublic(method.getModifiers()))
        .forEach(method ->
            assertThat(allowed)
                .as(method.getName())
                .containsAll(Arrays.asList(method.getParameterTypes())));
    assertThat(OutboxPayload.empty().status("canceled").toString()).doesNotContain("canceled");
  }

  private static String digits(int count) {
    StringBuilder value = new StringBuilder();
    for (int i = 0; i < count; i++) {
      value.append(RANDOM.nextInt(10));
    }
    return value.toString();
  }

  private static String hex(int bytes) {
    byte[] value = new byte[bytes];
    RANDOM.nextBytes(value);
    return HexFormat.of().formatHex(value);
  }
}
