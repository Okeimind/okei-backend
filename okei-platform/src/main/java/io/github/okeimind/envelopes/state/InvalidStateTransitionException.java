package io.github.okeimind.envelopes.state;

import io.github.okeimind.shared.DomainException;
import io.github.okeimind.shared.ErrorStatus;

/**
 * Transição fora da tabela da máquina. A mensagem é fixa e não traz id, estado nem outro dado do
 * recurso; a máquina e os estados ficam nos acessores, para o chamador decidir.
 */
public final class InvalidStateTransitionException extends DomainException {

  private static final long serialVersionUID = 1L;

  /** Código de erro da API. */
  public static final String CODE = "invalid_state_transition";

  private final String machine;
  private final String from;
  private final String to;

  InvalidStateTransitionException(String machine, String from, String to) {
    super(ErrorStatus.CONFLICT, CODE, "Transição de estado inválida.");
    this.machine = machine;
    this.from = from;
    this.to = to;
  }

  /** Nome da máquina. */
  public String machine() {
    return machine;
  }

  /** Nome da constante do estado de origem. */
  public String from() {
    return from;
  }

  /** Nome da constante do estado de destino. */
  public String to() {
    return to;
  }
}
