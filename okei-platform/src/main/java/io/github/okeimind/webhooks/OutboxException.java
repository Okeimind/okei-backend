package io.github.okeimind.webhooks;

/** Recusa do outbox. A mensagem é fixa por motivo e não traz payload, tenant nem texto do banco. */
public abstract class OutboxException extends RuntimeException {

  private static final long serialVersionUID = 1L;

  protected OutboxException(String message) {
    super(message);
  }
}
