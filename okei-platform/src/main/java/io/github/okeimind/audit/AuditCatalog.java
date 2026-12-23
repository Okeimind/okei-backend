package io.github.okeimind.audit;

import static io.github.okeimind.audit.AuditEventTypes.*;

import io.github.okeimind.audit.AuditRejectedException.Reason;
import io.github.okeimind.shared.Jcs;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * Catálogo dos tipos de evento da trilha: os campos de cada tipo, com a forma de cada um, e as
 * marcações de tipo automático (o único em que o ator {@code platform} grava) e de tipo de webhook
 * (o que o escritor do outbox grava).
 *
 * <p>Nenhuma forma aceita texto livre. Campo pessoal entra só como HMAC de 64 hexadecimais
 * minúsculos, calculado pelo serviço de HMAC da trilha sobre o valor normalizado ({@link
 * PersonalField}); imagem entra como SHA-256 do arquivo e referência opaca. O que fica em claro tem
 * forma fechada: referência opaca (uuid), instante UTC, versão, valor de uma lista fixa, contagem
 * ou booleano.
 *
 * <p>Só tipos {@code envelope.*}, {@code signer.*} e {@code document.*} e o tipo exato {@code
 * otp.sent} podem ser de webhook; a construção do catálogo recusa a marca em qualquer outro tipo,
 * inclusive nos outros {@code otp.*}.
 */
public final class AuditCatalog {

  /** Forma de um campo do {@code data}. */
  public enum Shape {
    /** HMAC-SHA256 do valor normalizado, 64 hexadecimais minúsculos. */
    HMAC,
    /** SHA-256 do arquivo, 64 hexadecimais minúsculos. */
    SHA256,
    /** Referência opaca: uuid em texto minúsculo. */
    REFERENCE,
    /** Instante UTC com milissegundos, como {@code 2026-12-12T10:00:00.000Z}. */
    INSTANT,
    /** Versão de texto, como {@code v3} ou {@code v2.1}. */
    VERSION,
    /** Um valor de uma lista fixa do campo. */
    ENUM,
    /**
     * Lista não vazia de valores distintos da lista fixa do campo, cada item conferido; sem lista
     * aninhada, sem nulo e sem texto fora da lista.
     */
    ENUM_LIST,
    /** Inteiro de 0 a 2^53 - 1. */
    COUNT,
    /** Booleano. */
    FLAG;

    boolean accepts(@Nullable Object value, Set<String> values) {
      return switch (this) {
        case HMAC, SHA256 -> value instanceof String text && HEX_64.matcher(text).matches();
        case REFERENCE -> value instanceof String text && isLowercaseUuid(text);
        case INSTANT -> value instanceof String text && isInstant(text);
        case VERSION -> value instanceof String text && VERSION_FORM.matcher(text).matches();
        case ENUM -> value instanceof String text && values.contains(text);
        case ENUM_LIST -> isEnumList(value, values);
        case COUNT ->
            (value instanceof Long || value instanceof Integer)
                && ((Number) value).longValue() >= 0
                && ((Number) value).longValue() <= Jcs.MAX_SAFE_INTEGER;
        case FLAG -> value instanceof Boolean;
      };
    }
  }

  /**
   * Campo de um tipo de evento. {@code values} só no {@link Shape#ENUM} e no {@link
   * Shape#ENUM_LIST}; {@code personal} só no {@link Shape#HMAC}, com a normalização antes do HMAC.
   */
  public record Field(
      String name,
      Shape shape,
      boolean required,
      Set<String> values,
      @Nullable PersonalField personal) {

    public Field {
      Objects.requireNonNull(name, "name");
      Objects.requireNonNull(shape, "shape");
      values = Set.copyOf(values);
      boolean listed = shape == Shape.ENUM || shape == Shape.ENUM_LIST;
      if (listed == values.isEmpty() || (shape == Shape.HMAC) != (personal != null)) {
        throw new IllegalArgumentException("invalid catalog field " + name);
      }
    }

    /** Se o valor tem a forma do campo. */
    public boolean accepts(@Nullable Object value) {
      return shape.accepts(value, values);
    }
  }

  /** Tipo de evento com os campos e as duas marcações. */
  public record EventType(
      String name, Map<String, Field> fields, boolean automatic, boolean webhook) {

    public EventType {
      Objects.requireNonNull(name, "name");
      fields = Collections.unmodifiableMap(new LinkedHashMap<>(fields));
      if (webhook && !mayBeWebhook(name)) {
        throw new IllegalArgumentException(
            "only envelope, signer and document types and otp.sent are webhooks");
      }
    }
  }

  private static final Pattern HEX_64 = Pattern.compile("[0-9a-f]{64}");
  private static final Pattern VERSION_FORM =
      Pattern.compile("v[1-9][0-9]{0,3}(\\.[0-9]{1,4}){0,2}");
  private static final Pattern INSTANT_FORM =
      Pattern.compile("[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}\\.[0-9]{3}Z");
  private static final Pattern WEBHOOK_AREAS = Pattern.compile("(envelope|signer|document)\\..+");

  /** Única exceção às áreas de webhook: o tipo exato, sem a área {@code otp.*}. */
  private static final String WEBHOOK_OTP_TYPE = "otp.sent";

  /** Formato dos campos {@link Shape#INSTANT}. */
  private static final DateTimeFormatter INSTANT_FORMAT =
      DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);

  private static final Set<String> CHANNELS = Set.of("email", "sms");

  /** Escopos de API, a lista fechada do contrato. */
  private static final Set<String> API_SCOPES =
      Set.of(
          "envelopes:read",
          "envelopes:write",
          "files:write",
          "webhooks:manage",
          "credentials:manage",
          "accounts:manage",
          "usage:read");

  /** Campos que o PATCH da conta muda, a lista fechada da rota. */
  private static final Set<String> ACCOUNT_FIELDS =
      Set.of(
          "name",
          "document_retention_years",
          "image_retention_days",
          "requires_unique_external_reference",
          "requires_geolocation",
          "otp_moment",
          "rate_limit_per_minute");

  private static final Set<String> DESTRUCTION_REASONS =
      Set.of("retention", "data_subject", "controller");

  private static final Map<String, EventType> TYPES = build();

  private AuditCatalog() {}

  /** Tipo do catálogo com esse nome. */
  public static Optional<EventType> type(String name) {
    return Optional.ofNullable(TYPES.get(name));
  }

  /** Todos os tipos, na ordem do catálogo. */
  public static Collection<EventType> types() {
    return TYPES.values();
  }

  /** Se o tipo é automático: o único em que o ator {@code platform} grava. */
  public static boolean isAutomatic(String type) {
    EventType found = TYPES.get(type);
    return found != null && found.automatic();
  }

  /** Se o tipo é de webhook: o escritor do outbox grava todo evento desse tipo. */
  public static boolean isWebhook(String type) {
    EventType found = TYPES.get(type);
    return found != null && found.webhook();
  }

  /** Instante no formato dos campos {@link Shape#INSTANT}, truncado em milissegundos. */
  public static String instant(Instant instant) {
    return INSTANT_FORMAT.format(instant);
  }

  /**
   * Confere os dados contra o tipo: nenhum campo fora do tipo, todo campo obrigatório presente e
   * cada valor na forma do campo.
   *
   * @throws AuditRejectedException com {@link Reason#UNKNOWN_TYPE}, {@link Reason#UNKNOWN_FIELD},
   *     {@link Reason#MISSING_FIELD} ou {@link Reason#INVALID_FIELD}
   */
  public static void check(String type, Map<String, ? extends @Nullable Object> data) {
    EventType found = TYPES.get(type);
    if (found == null) {
      throw new AuditRejectedException(Reason.UNKNOWN_TYPE);
    }
    for (Map.Entry<String, ? extends @Nullable Object> entry : data.entrySet()) {
      Field field = found.fields().get(entry.getKey());
      if (field == null) {
        throw new AuditRejectedException(Reason.UNKNOWN_FIELD);
      }
      if (!field.accepts(entry.getValue())) {
        throw new AuditRejectedException(Reason.INVALID_FIELD);
      }
    }
    for (Field field : found.fields().values()) {
      if (field.required() && !data.containsKey(field.name())) {
        throw new AuditRejectedException(Reason.MISSING_FIELD);
      }
    }
  }

  /** Se o tipo pode levar a marca de webhook: as três áreas e o tipo exato {@code otp.sent}. */
  static boolean mayBeWebhook(String type) {
    return WEBHOOK_AREAS.matcher(type).matches() || WEBHOOK_OTP_TYPE.equals(type);
  }

  private static boolean isEnumList(@Nullable Object value, Set<String> values) {
    if (!(value instanceof List<?> list) || list.isEmpty() || list.size() > values.size()) {
      return false;
    }
    Set<Object> seen = new HashSet<>();
    for (Object item : list) {
      if (!(item instanceof String text) || !values.contains(text) || !seen.add(text)) {
        return false;
      }
    }
    return true;
  }

  private static boolean isLowercaseUuid(String text) {
    if (text.length() != 36) {
      return false;
    }
    try {
      return UUID.fromString(text).toString().equals(text);
    } catch (IllegalArgumentException e) {
      return false;
    }
  }

  private static boolean isInstant(String text) {
    if (!INSTANT_FORM.matcher(text).matches()) {
      return false;
    }
    try {
      return instant(Instant.parse(text)).equals(text);
    } catch (DateTimeParseException e) {
      return false;
    }
  }

  // Montagem

  private static Map<String, EventType> build() {
    Map<String, EventType> types = new LinkedHashMap<>();
    Builder b = new Builder(types);

    b.type(ENVELOPE_CREATED).webhook().add();
    b.type(SIGNER_ADDED)
        .ref("signer_id", true)
        .hmac("name_hmac", PersonalField.NAME)
        .hmac("email_hmac", PersonalField.EMAIL)
        .hmac("phone_hmac", PersonalField.PHONE)
        .add();
    b.type(ENVELOPE_SENT).add();
    b.type(SIGNER_VIEWED)
        .webhook()
        .ref("signer_id", true)
        .hmac("ip_hmac", PersonalField.IP)
        .hmac("ua_hmac", PersonalField.USER_AGENT)
        .add();
    b.type(OTP_SENT)
        .webhook()
        .ref("signer_id", true)
        .oneOf("channel", true, CHANNELS)
        .hmac("destination_hmac", PersonalField.CONTACT)
        .hmac("ip_hmac", PersonalField.IP)
        .add();
    b.type(OTP_ATTEMPTED)
        .ref("signer_id", true)
        .flag("verified", true)
        .hmac("ip_hmac", PersonalField.IP)
        .add();
    b.type(OTP_BLOCKED).ref("signer_id", true).hmac("ip_hmac", PersonalField.IP).add();
    b.type(SIGNER_CONSENTED)
        .ref("signer_id", true)
        .field("consent_version", Shape.VERSION, true)
        .hmac("ip_hmac", PersonalField.IP)
        .hmac("ua_hmac", PersonalField.USER_AGENT)
        .add();
    b.type(EVIDENCE_DATA_COLLECTED)
        .ref("signer_id", true)
        .hmac("cpf_hmac", PersonalField.CPF)
        .hmac("birth_date_hmac", PersonalField.BIRTH_DATE)
        .hmac("geo_hmac", PersonalField.GEOLOCATION)
        .hmac("ip_hmac", PersonalField.IP)
        .add();
    b.type(EVIDENCE_IMAGE_COLLECTED)
        .ref("signer_id", true)
        .oneOf("kind", true, Set.of("selfie", "document"))
        .field("file_sha256", Shape.SHA256, true)
        .ref("object_ref", true)
        .add();
    b.type(SIGNER_SIGNED)
        .webhook()
        .ref("signer_id", true)
        .hmac("ip_hmac", PersonalField.IP)
        .hmac("ua_hmac", PersonalField.USER_AGENT)
        .hmac("geo_hmac", PersonalField.GEOLOCATION)
        .add();
    b.type(SIGNER_REFUSED)
        .webhook()
        .ref("signer_id", true)
        .ref("reason_ref", false)
        .hmac("reason_hmac", PersonalField.FREE_TEXT)
        .add();
    b.type(ENVELOPE_CANCELED)
        .webhook()
        .ref("signer_id", false)
        .ref("reason_ref", false)
        .hmac("reason_hmac", PersonalField.FREE_TEXT)
        .add();
    b.type(SIGNER_CONTACT_UPDATED)
        .ref("signer_id", true)
        .oneOf("channel", true, CHANNELS)
        .hmac("old_contact_hmac", PersonalField.CONTACT)
        .hmac("new_contact_hmac", PersonalField.CONTACT)
        .add();
    b.type(SIGNER_LINK_REISSUED).ref("signer_id", true).add();
    b.type(SIGNER_REMINDED).ref("signer_id", true).oneOf("channel", false, CHANNELS).add();
    b.type(DOCUMENT_DOWNLOADED)
        .ref("signer_id", false)
        .ref("document_id", false)
        .hmac("ip_hmac", PersonalField.IP)
        .hmac("ua_hmac", PersonalField.USER_AGENT)
        .add();
    b.type(DOCUMENT_SEALED).automatic().ref("document_id", true).add();
    b.type(ENVELOPE_EXPIRED).automatic().webhook().add();
    b.type(ENVELOPE_COMPLETED).automatic().webhook().add();
    b.type(SIGNER_KEY_DESTROYED)
        .automatic()
        .ref("signer_id", true)
        .ref("key_ref", true)
        .oneOf("reason", true, DESTRUCTION_REASONS)
        .field("destroyed_at", Shape.INSTANT, true)
        .add();

    b.type(SUBJECT_REQUEST_RECEIVED).ref("request_ref", true).add();
    b.type(SUBJECT_REQUEST_DECIDED)
        .ref("request_ref", true)
        .oneOf("decision", true, Set.of("accepted", "refused"))
        .add();
    b.type(RETENTION_PURGED).automatic().add();
    b.type(AUDIT_CHECKPOINT_CREATED).automatic().field("checkpoint_id", Shape.COUNT, true).add();

    for (String credential : List.of(CREDENTIAL_CREATED, CREDENTIAL_ROTATED, CREDENTIAL_REVOKED)) {
      b.type(credential)
          .ref("credential_id", true)
          .oneOfMany("scopes", true, API_SCOPES)
          .field("expires_at", Shape.INSTANT, false)
          .add();
    }
    b.type(CREDENTIAL_NOT_FOUND_SUMMARY)
        .automatic()
        .ref("credential_id", true)
        .field("not_found_count", Shape.COUNT, true)
        .field("period_start", Shape.INSTANT, true)
        .field("period_end", Shape.INSTANT, true)
        .add();
    b.type(CREDENTIAL_USAGE_SUMMARY)
        .automatic()
        .ref("credential_id", true)
        .field("request_count", Shape.COUNT, true)
        .field("not_found_count", Shape.COUNT, true)
        .field("last_used_at", Shape.INSTANT, true)
        .field("period_start", Shape.INSTANT, true)
        .field("period_end", Shape.INSTANT, true)
        .add();
    b.type(ACCOUNT_CREATED).ref("credential_id", true).add();
    b.type(ACCOUNT_UPDATED).oneOfMany("changed_fields", true, ACCOUNT_FIELDS).add();
    b.type(ACCOUNT_DEACTIVATED).add();
    b.type(ORGANIZATION_CREATED).add();
    b.type(ORGANIZATION_DEACTIVATED).add();
    b.type(ORGANIZATION_REACTIVATED).add();
    b.type(PANEL_USER_SIGNED_IN).add();
    b.type(SUPPORT_SESSION_OPENED).ref("reason_ref", true).add();
    b.type(SUPPORT_SESSION_CLOSED).add();
    return Collections.unmodifiableMap(types);
  }

  /** Montagem de um tipo por vez. */
  private static final class Builder {
    private final Map<String, EventType> types;
    private @Nullable String name;
    private Map<String, Field> fields = new LinkedHashMap<>();
    private boolean automatic;
    private boolean webhook;

    Builder(Map<String, EventType> types) {
      this.types = types;
    }

    Builder type(String type) {
      name = type;
      fields = new LinkedHashMap<>();
      automatic = false;
      webhook = false;
      return this;
    }

    Builder automatic() {
      automatic = true;
      return this;
    }

    Builder webhook() {
      webhook = true;
      return this;
    }

    Builder ref(String field, boolean required) {
      return field(field, Shape.REFERENCE, required);
    }

    Builder flag(String field, boolean required) {
      return field(field, Shape.FLAG, required);
    }

    Builder hmac(String field, PersonalField personal) {
      return hmac(field, personal, false);
    }

    Builder hmac(String field, PersonalField personal, boolean required) {
      return put(new Field(field, Shape.HMAC, required, Set.of(), personal));
    }

    Builder oneOf(String field, boolean required, Set<String> values) {
      return put(new Field(field, Shape.ENUM, required, values, null));
    }

    Builder oneOfMany(String field, boolean required, Set<String> values) {
      return put(new Field(field, Shape.ENUM_LIST, required, values, null));
    }

    Builder field(String field, Shape shape, boolean required) {
      return put(new Field(field, shape, required, Set.of(), null));
    }

    private Builder put(Field field) {
      if (fields.putIfAbsent(field.name(), field) != null) {
        throw new IllegalStateException("repeated catalog field " + field.name());
      }
      return this;
    }

    void add() {
      String type = Objects.requireNonNull(name, "name");
      if (types.putIfAbsent(type, new EventType(type, fields, automatic, webhook)) != null) {
        throw new IllegalStateException("repeated catalog type " + type);
      }
    }
  }
}
