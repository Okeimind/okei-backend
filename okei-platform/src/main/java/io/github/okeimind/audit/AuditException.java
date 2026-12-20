package io.github.okeimind.audit;

/**
 * Recusa da trilha. A mensagem é fixa por motivo e não traz o payload, o ator nem o texto do banco.
 */
public abstract class AuditException extends RuntimeException {

  private static final long serialVersionUID = 1L;

  protected AuditException(String message) {
    super(message);
  }
}
