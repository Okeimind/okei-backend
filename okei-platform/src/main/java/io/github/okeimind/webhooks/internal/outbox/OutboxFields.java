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
import static io.github.okeimind.webhooks.OutboxPayload.MASKED_DESTINATION;
import static io.github.okeimind.webhooks.OutboxPayload.SIGNER_ID;
import static io.github.okeimind.webhooks.OutboxPayload.STATUS;

import io.github.okeimind.webhooks.OutboxRejectedException;
import io.github.okeimind.webhooks.OutboxRejectedException.Reason;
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
 * {@code otp.sent} leva o signatário, o canal e o destino mascarado, sem status.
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
  static void check(TypeFields expected, Map<String, String> fields) {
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
    for (Map.Entry<String, String> field : fields.entrySet()) {
      if (!accepts(expected, field.getKey(), field.getValue())) {
        throw new OutboxRejectedException(Reason.INVALID_FIELD);
      }
    }
  }

  private static boolean accepts(TypeFields expected, String name, String value) {
    return switch (name) {
      case SIGNER_ID -> isLowercaseUuid(value);
      case STATUS -> value.equals(expected.status());
      case CHANNEL -> CHANNELS.contains(value);
      case MASKED_DESTINATION -> MASKED.matcher(value).matches() && value.contains("***");
      default -> false;
    };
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
    types.put(ENVELOPE_CREATED, new TypeFields(Set.of(STATUS), "in_progress"));
    types.put(SIGNER_VIEWED, new TypeFields(Set.of(SIGNER_ID, STATUS), "viewed"));
    types.put(OTP_SENT, new TypeFields(Set.of(SIGNER_ID, CHANNEL, MASKED_DESTINATION), null));
    types.put(SIGNER_SIGNED, new TypeFields(Set.of(SIGNER_ID, STATUS), "signed"));
    types.put(SIGNER_REFUSED, new TypeFields(Set.of(SIGNER_ID, STATUS), "refused"));
    types.put(ENVELOPE_CANCELED, new TypeFields(Set.of(STATUS), "canceled"));
    types.put(ENVELOPE_EXPIRED, new TypeFields(Set.of(STATUS), "expired"));
    types.put(ENVELOPE_COMPLETED, new TypeFields(Set.of(STATUS), "completed"));
    return Map.copyOf(types);
  }
}
