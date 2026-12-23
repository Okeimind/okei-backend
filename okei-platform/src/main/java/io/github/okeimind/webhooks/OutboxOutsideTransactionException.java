package io.github.okeimind.webhooks;

/** O escritor do outbox foi chamado sem transação ativa. A recusa vem antes de qualquer SQL. */
public final class OutboxOutsideTransactionException extends OutboxException {

  private static final long serialVersionUID = 1L;

  public OutboxOutsideTransactionException() {
    super("outbox writes need the caller's active transaction");
  }
}
