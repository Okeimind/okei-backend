package io.github.okeimind.tenancy.environment;

import java.util.Objects;

/**
 * Recusa da chave de objeto antes de qualquer chamada ao storage. A mensagem é fixa por motivo e
 * não traz a chave, o escopo nem o ambiente pedido.
 */
public class ObjectKeyRefusedException extends RuntimeException {

  private static final long serialVersionUID = 1L;

  /** Motivo da recusa. */
  public enum Reason {
    /** A chave está fora do formato de chave de objeto. */
    MALFORMED("the object key is malformed"),
    /** O primeiro segmento não é exatamente {@code production} nem {@code sandbox}. */
    NO_ENVIRONMENT_SEGMENT("the object key does not start with an environment segment"),
    /** O primeiro segmento é o outro ambiente, diferente do ambiente do escopo. */
    OTHER_ENVIRONMENT("the object key belongs to another environment");

    private final String message;

    Reason(String message) {
      this.message = message;
    }
  }

  private final Reason reason;

  public ObjectKeyRefusedException(Reason reason) {
    super(Objects.requireNonNull(reason, "reason").message);
    this.reason = reason;
  }

  public Reason reason() {
    return reason;
  }
}
