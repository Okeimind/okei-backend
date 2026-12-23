package io.github.okeimind.webhooks;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Campos de tipo do payload do outbox. O montador recebe só ids e valores já mascarados: o id do
 * signatário, o status, o canal e o destino mascarado copiado do que a API mostra. Ele não recebe
 * entidade do envelope nem do signatário, e não mascara nada.
 *
 * <p>O {@code event_id}, o tipo, o envelope e a conta entram pelo escritor. A lista de campos de
 * cada tipo é conferida pelo escritor antes de gravar.
 */
public final class OutboxPayload {

  /** Nome do campo do id do signatário. */
  public static final String SIGNER_ID = "signer_id";

  /** Nome do campo de status. */
  public static final String STATUS = "status";

  /** Nome do campo de canal. */
  public static final String CHANNEL = "channel";

  /** Nome do campo do destino mascarado. */
  public static final String MASKED_DESTINATION = "masked_destination";

  private final Map<String, String> fields;

  private OutboxPayload(Map<String, String> fields) {
    this.fields = Collections.unmodifiableMap(new LinkedHashMap<>(fields));
  }

  /** Payload sem campos de tipo. */
  public static OutboxPayload empty() {
    return new OutboxPayload(Map.of());
  }

  /** Com o status do envelope ou do signatário, como a API o escreve. */
  public OutboxPayload status(String status) {
    return with(STATUS, Objects.requireNonNull(status, "status"));
  }

  /** Com o id do signatário. */
  public OutboxPayload signer(UUID signerId) {
    return with(SIGNER_ID, Objects.requireNonNull(signerId, "signerId").toString());
  }

  /** Com o canal, {@code email} ou {@code sms}. */
  public OutboxPayload channel(String channel) {
    return with(CHANNEL, Objects.requireNonNull(channel, "channel"));
  }

  /** Com o destino já mascarado, o mesmo valor que a API mostra. */
  public OutboxPayload maskedDestination(String masked) {
    return with(MASKED_DESTINATION, Objects.requireNonNull(masked, "masked"));
  }

  /** Campos de tipo, na ordem em que entraram. */
  public Map<String, String> fields() {
    return fields;
  }

  private OutboxPayload with(String name, String value) {
    Map<String, String> next = new LinkedHashMap<>(fields);
    next.put(name, value);
    return new OutboxPayload(next);
  }

  @Override
  public String toString() {
    return "OutboxPayload[redacted]";
  }
}
