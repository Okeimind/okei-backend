package io.github.okeimind.privacy.crypto;

/**
 * Nome de tabela ou de coluna fora da regra do vínculo: ASCII {@code [a-z0-9_]}, de 1 a 63 bytes. A
 * conferência acontece na criação do vínculo, antes de cifrar e de decifrar. A mensagem diz a parte
 * e o problema, sem o nome recebido.
 */
public final class InvalidBindingException extends CryptoException {

  private static final long serialVersionUID = 1L;

  /** Parte do vínculo recusada. */
  public enum Part {
    TABLE,
    COLUMN
  }

  /** Motivo da recusa. */
  public enum Problem {
    EMPTY,
    TOO_LONG,
    INVALID_CHARACTER
  }

  private final Part part;
  private final Problem problem;

  InvalidBindingException(Part part, Problem problem) {
    super(
        (part == Part.TABLE ? "table" : "column")
            + " name must have 1 to 63 bytes of [a-z0-9_]: "
            + problem.name().toLowerCase(java.util.Locale.ROOT));
    this.part = part;
    this.problem = problem;
  }

  public Part part() {
    return part;
  }

  public Problem problem() {
    return problem;
  }
}
