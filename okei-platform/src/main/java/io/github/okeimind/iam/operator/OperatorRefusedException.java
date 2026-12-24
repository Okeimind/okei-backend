package io.github.okeimind.iam.operator;

/**
 * Recusa da identidade de operador. A mesma mensagem vale para o argumento ausente, malformado, de
 * operador inexistente e de operador inativo: a recusa não diz se o operador existe.
 */
public final class OperatorRefusedException extends RuntimeException {

  private static final long serialVersionUID = 1L;

  /** Mensagem única da recusa. */
  public static final String MESSAGE = "operator identity not accepted";

  public OperatorRefusedException() {
    super(MESSAGE, null, false, false);
  }
}
