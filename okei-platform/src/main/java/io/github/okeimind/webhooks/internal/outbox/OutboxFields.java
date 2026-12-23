package io.github.okeimind.webhooks.internal.outbox;

import static io.github.okeimind.audit.AuditEventTypes.ENVELOPE_CANCELED;
import static io.github.okeimind.audit.AuditEventTypes.ENVELOPE_COMPLETED;
import static io.github.okeimind.audit.AuditEventTypes.ENVELOPE_CREATED;
import static io.github.okeimind.audit.AuditEventTypes.ENVELOPE_EXPIRED;
import static io.github.okeimind.audit.AuditEventTypes.OTP_SENT;
import static io.github.okeimind.audit.AuditEventTypes.SIGNER_REFUSED;
import static io.github.okeimind.audit.AuditEventTypes.SIGNER_SIGNED;
import static io.github.okeimind.audit.AuditEventTypes.SIGNER_VIEWED;
import static io.github.okeimind.webhooks.OutboxPayload.CHANNEL;
import static io.github.okeimind.webhooks.OutboxPayload.EXTERNAL_REFERENCE;
import static io.github.okeimind.webhooks.OutboxPayload.MASKED_DESTINATION;
import static io.github.okeimind.webhooks.OutboxPayload.SIGNER_EXTERNAL_REFERENCE;
import static io.github.okeimind.webhooks.OutboxPayload.SIGNER_ID;
import static io.github.okeimind.webhooks.OutboxPayload.STATUS;

import io.github.okeimind.webhooks.OutboxRejectedException;
import io.github.okeimind.webhooks.OutboxRejectedException.Reason;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * Campos de cada tipo de webhook no payload do outbox, além de {@code event_id}, {@code type},
 * {@code envelope_id} e {@code account_id}, que o escritor acrescenta. Todo campo do tipo é
 * obrigatório e nenhum outro entra.
 *
 * <p>O status de cada tipo é o valor único que o envelope ou o signatário tem depois do evento. O
 * {@code otp.sent} leva o signatário, o canal e o destino mascarado, sem status. Todo tipo leva o
 * {@code external_reference} do envelope, e os tipos com {@code signer_id} levam também o {@code
 * signer_external_reference}: o texto do integrador, como está gravado, ou nulo. A referência é o
 * único texto livre do payload e só se recusa a que não é texto bem formado.
 */
final class OutboxFields {

  /** Campos e status de um tipo. */
  record TypeFields(Set<String> names, @Nullable String status) {}

  private static final Set<String> CHANNELS = Set.of("email", "sms");

  /**
   * Destino mascarado: de 3 a 320 caracteres ASCII visíveis ou espaço, sem espaço nas pontas, com
   * pelo menos três asteriscos seguidos. A máscara é a da API; aqui só se recusa o que não tem
   * forma de valor mascarado, como um contato em claro.
   */
  private static final Pattern MASKED =
      Pattern.compile("[\\x21-\\x7e][\\x20-\\x7e]{1,318}[\\x21-\\x7e]");

  private static final Map<String, TypeFields> TYPES = build();

  private OutboxFields() {}

  /** Campos do tipo, se o tipo tem lista. */
  static Optional<TypeFields> of(String type) {
    return Optional.ofNullable(TYPES.get(type));
  }

  /** Tipos com lista de campos. */
  static Set<String> types() {
    return TYPES.keySet();
  }

  /**
   * Confere os campos contra o tipo: nenhum fora da lista, todos presentes e cada valor na forma.
   *
   * @throws OutboxRejectedException com {@link Reason#UNKNOWN_FIELD}, {@link Reason#MISSING_FIELD}
   *     ou {@link Reason#INVALID_FIELD}
   */
  static void check(TypeFields expected, Map<String, @Nullable String> fields) {
    for (String name : fields.keySet()) {
      if (!expected.names().contains(name)) {
        throw new OutboxRejectedException(Reason.UNKNOWN_FIELD);
      }
    }
    for (String name : expected.names()) {
      if (!fields.containsKey(name)) {
        throw new OutboxRejectedException(Reason.MISSING_FIELD);
      }
    }
    for (Map.Entry<String, @Nullable String> field : fields.entrySet()) {
      if (!accepts(expected, field.getKey(), field.getValue())) {
        throw new OutboxRejectedException(Reason.INVALID_FIELD);
      }
    }
  }

  private static boolean accepts(TypeFields expected, String name, @Nullable String value) {
    if (name.equals(EXTERNAL_REFERENCE) || name.equals(SIGNER_EXTERNAL_REFERENCE)) {
      return value == null || isWellFormed(value);
    }
    if (value == null) {
      return false;
    }
    return switch (name) {
      case SIGNER_ID -> isLowercaseUuid(value);
      case STATUS -> value.equals(expected.status());
      case CHANNEL -> CHANNELS.contains(value);
      case MASKED_DESTINATION -> MASKED.matcher(value).matches() && value.contains("***");
      default -> false;
    };
  }

  /** Texto sem surrogate isolado, que o JSON canônico do payload consegue escrever. */
  private static boolean isWellFormed(String text) {
    for (int i = 0; i < text.length(); i++) {
      char c = text.charAt(i);
      if (Character.isHighSurrogate(c)
          && i + 1 < text.length()
          && Character.isLowSurrogate(text.charAt(i + 1))) {
        i++;
      } else if (Character.isSurrogate(c)) {
        return false;
      }
    }
    return true;
  }

  private static boolean isLowercaseUuid(String text) {
    try {
      return text.length() == 36 && UUID.fromString(text).toString().equals(text);
    } catch (IllegalArgumentException e) {
      return false;
    }
  }

  private static Map<String, TypeFields> build() {
    Map<String, TypeFields> types = new LinkedHashMap<>();
    types.put(ENVELOPE_CREATED, envelope("in_progress"));
    types.put(SIGNER_VIEWED, signer(Set.of(STATUS), "viewed"));
    types.put(OTP_SENT, signer(Set.of(CHANNEL, MASKED_DESTINATION), null));
    types.put(SIGNER_SIGNED, signer(Set.of(STATUS), "signed"));
    types.put(SIGNER_REFUSED, signer(Set.of(STATUS), "refused"));
    types.put(ENVELOPE_CANCELED, envelope("canceled"));
    types.put(ENVELOPE_EXPIRED, envelope("expired"));
    types.put(ENVELOPE_COMPLETED, envelope("completed"));
    return Map.copyOf(types);
  }

  /** Tipo de envelope: o status e a referência do envelope. */
  private static TypeFields envelope(String status) {
    return new TypeFields(Set.of(STATUS, EXTERNAL_REFERENCE), status);
  }

  /** Tipo de signatário: os campos dados, o id e a referência do signatário e a do envelope. */
  private static TypeFields signer(Set<String> names, @Nullable String status) {
    Set<String> all = new HashSet<>(names);
    all.add(SIGNER_ID);
    all.add(SIGNER_EXTERNAL_REFERENCE);
    all.add(EXTERNAL_REFERENCE);
    return new TypeFields(Set.copyOf(all), status);
  }
}
