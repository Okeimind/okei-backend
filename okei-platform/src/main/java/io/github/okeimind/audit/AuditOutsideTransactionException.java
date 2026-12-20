package io.github.okeimind.audit;

/**
 * O {@code append} ou a criação de cadeia foram chamados sem transação ativa. A recusa vem antes de
 * qualquer SQL; nada é gravado.
 */
public final class AuditOutsideTransactionException extends AuditException {

  private static final long serialVersionUID = 1L;

  public AuditOutsideTransactionException() {
    super("audit writes need the caller's active transaction");
  }
}
