package io.github.okeimind.webhooks.internal.outbox;

import io.github.okeimind.audit.AppendedEvent;
import io.github.okeimind.audit.AuditCatalog;
import io.github.okeimind.audit.AuditScope;
import io.github.okeimind.webhooks.OutboxEvent;
import io.github.okeimind.webhooks.OutboxOutsideTransactionException;
import io.github.okeimind.webhooks.OutboxPayload;
import io.github.okeimind.webhooks.OutboxRejectedException;
import io.github.okeimind.webhooks.OutboxRejectedException.Reason;
import io.github.okeimind.webhooks.OutboxWriter;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * {@link OutboxWriter} sobre o {@link OutboxRows}. Confere a transação, o tipo, o escopo e o
 * payload antes de qualquer SQL e traduz a recusa do proxy {@code MANDATORY} para {@link
 * OutboxOutsideTransactionException}.
 *
 * <p>Toda recusa vai ao log com no máximo o motivo, o tipo do evento (só quando está no formato) e
 * o {@code event_id} já gerado. Nunca o payload, o tenant nem o texto do banco.
 */
public final class CheckedOutboxWriter implements OutboxWriter {

  private static final Logger LOG = LoggerFactory.getLogger(CheckedOutboxWriter.class);

  /** Tipo no formato da coluna: área e ação em minúsculas. */
  private static final Pattern TYPE =
      Pattern.compile("[a-z][a-z0-9_]{0,31}\\.[a-z][a-z0-9_]{0,31}");

  private final OutboxRows rows;

  public CheckedOutboxWriter(OutboxRows rows) {
    this.rows = Objects.requireNonNull(rows, "rows");
  }

  @Override
  public OutboxEvent outbox(AppendedEvent appended, OutboxPayload payload) {
    Objects.requireNonNull(appended, "appended");
    Objects.requireNonNull(payload, "payload");
    String type = appended.type();
    if (!TransactionSynchronizationManager.isActualTransactionActive()) {
      throw refused("outside_transaction", type, null, new OutboxOutsideTransactionException());
    }
    OutboxFields.TypeFields fields =
        AuditCatalog.isWebhook(type) ? OutboxFields.of(type).orElse(null) : null;
    if (fields == null) {
      throw rejected(type, Reason.NOT_WEBHOOK_TYPE);
    }
    if (appended.scope().type() != AuditScope.Type.ENVELOPE) {
      throw rejected(type, Reason.NOT_ENVELOPE_SCOPE);
    }
    try {
      OutboxFields.check(fields, payload.fields());
    } catch (OutboxRejectedException e) {
      throw refused(e.reason().name(), type, null, e);
    }
    UUID[] eventId = new UUID[1];
    try {
      return rows.write(appended, payload.fields(), eventId);
    } catch (IllegalTransactionStateException e) {
      if (TransactionSynchronizationManager.isActualTransactionActive()) {
        throw e;
      }
      throw refused("outside_transaction", type, null, new OutboxOutsideTransactionException());
    } catch (OutboxRejectedException e) {
      throw refused(e.reason().name(), type, eventId[0], e);
    }
  }

  private static OutboxRejectedException rejected(String type, Reason reason) {
    return refused(reason.name(), type, null, new OutboxRejectedException(reason));
  }

  /** Registra a recusa sem dado do evento e devolve a exceção para o chamador lançar. */
  private static <E extends RuntimeException> E refused(
      String reason, String type, @Nullable UUID eventId, E failure) {
    String safeType = TYPE.matcher(type).matches() ? type : "invalid";
    LOG.warn(
        "outbox write refused: reason={} type={} event_id={}",
        reason,
        safeType,
        eventId == null ? "none" : eventId);
    return failure;
  }
}
