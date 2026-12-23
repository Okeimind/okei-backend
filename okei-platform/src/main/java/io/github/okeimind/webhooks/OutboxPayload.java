package io.github.okeimind.webhooks;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * Campos de tipo do payload do outbox. O montador recebe só ids, valores já mascarados e as
 * referências do integrador como texto: o id do signatário, o status, o canal, o destino mascarado
 * copiado do que a API mostra e o {@code external_reference} do envelope e do signatário, como
 * estão gravados na mesma transação. Ele não recebe entidade do envelope nem do signatário, não
 * mascara nada e não muda a referência.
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

  /** Nome do campo da referência do integrador no envelope. */
  public static final String EXTERNAL_REFERENCE = "external_reference";

  /** Nome do campo da referência do integrador no signatário. */
  public static final String SIGNER_EXTERNAL_REFERENCE = "signer_external_reference";

  private final Map<String, @Nullable String> fields;

  private OutboxPayload(Map<String, @Nullable String> fields) {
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

  /**
   * Com o {@code external_reference} do envelope, como está gravado, ou nulo quando o envelope não
   * tem referência. Todo tipo de webhook leva este campo.
   */
  public OutboxPayload envelopeReference(@Nullable String externalReference) {
    return with(EXTERNAL_REFERENCE, externalReference);
  }

  /**
   * Com o {@code external_reference} do signatário, como está gravado, ou nulo quando o signatário
   * não tem referência. Os tipos que levam {@code signer_id} levam também este campo.
   */
  public OutboxPayload signerReference(@Nullable String externalReference) {
    return with(SIGNER_EXTERNAL_REFERENCE, externalReference);
  }

  /** Campos de tipo, na ordem em que entraram. As referências podem ter valor nulo. */
  public Map<String, @Nullable String> fields() {
    return fields;
  }

  private OutboxPayload with(String name, @Nullable String value) {
    Map<String, @Nullable String> next = new LinkedHashMap<>(fields);
    next.put(name, value);
    return new OutboxPayload(next);
  }

  @Override
  public String toString() {
    return "OutboxPayload[redacted]";
  }
}
