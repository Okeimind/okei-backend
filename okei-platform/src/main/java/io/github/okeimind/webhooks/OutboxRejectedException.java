package io.github.okeimind.webhooks;

import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Recusa de uma escrita no outbox, com o motivo. A mensagem é fixa por motivo. Quando a recusa vem
 * do banco, a exceção guarda só o SQLSTATE, sem a causa: o texto do PostgreSQL pode trazer a linha
 * recusada, com o payload.
 */
public final class OutboxRejectedException extends OutboxException {

  private static final long serialVersionUID = 1L;

  /** Motivo da recusa. */
  public enum Reason {
    /** O tipo do evento não é de webhook no catálogo da trilha. */
    NOT_WEBHOOK_TYPE("the event type is not a webhook type"),
    /** O evento não é de escopo de envelope. */
    NOT_ENVELOPE_SCOPE("outbox events belong to an envelope"),
    /** O contexto de tenant não é o de uma conta, ou não é o do evento. */
    SCOPE_MISMATCH("the tenant context does not match the outbox event"),
    /** O payload tem um campo que o tipo não tem. */
    UNKNOWN_FIELD("the outbox payload has a field that its type does not have"),
    /** Falta um campo do tipo no payload. */
    MISSING_FIELD("the outbox payload lacks a field of its type"),
    /** Valor fora da forma do campo. */
    INVALID_FIELD("an outbox payload field does not have the expected shape"),
    /** O banco recusou a escrita: restrição, chave, política ou permissão. */
    WRITE_FAILED("the database refused the outbox write");

    private final String message;

    Reason(String message) {
      this.message = message;
    }
  }

  private final Reason reason;
  private final @Nullable String sqlState;

  public OutboxRejectedException(Reason reason) {
    this(reason, null);
  }

  public OutboxRejectedException(Reason reason, @Nullable String sqlState) {
    super(Objects.requireNonNull(reason, "reason").message);
    this.reason = reason;
    this.sqlState = sqlState;
  }

  public Reason reason() {
    return reason;
  }

  /** SQLSTATE da recusa do banco, ou nulo quando a recusa não veio dele. */
  public @Nullable String sqlState() {
    return sqlState;
  }
}
