package io.github.okeimind.ops;

import java.util.Objects;

/**
 * Falha que não adianta repetir. O tratador que a lança leva o job direto a {@code failed}, sem
 * esgotar as tentativas. A fila registra a classe da causa, nunca a mensagem.
 */
public final class PermanentJobFailureException extends RuntimeException {

  private static final long serialVersionUID = 1L;

  public PermanentJobFailureException(Throwable cause) {
    super("permanent job failure", Objects.requireNonNull(cause, "cause"));
  }
}
