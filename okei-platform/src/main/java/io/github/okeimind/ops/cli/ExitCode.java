package io.github.okeimind.ops.cli;

/** Códigos de saída da ferramenta. Zero só no sucesso. */
final class ExitCode {

  static final int OK = 0;

  /** Falha inesperada. */
  static final int UNEXPECTED = 1;

  /** Comando ou opção inválidos, recusados antes do banco. */
  static final int USAGE = 2;

  /**
   * Identidade de operador recusada, igual nos casos ausente, malformado, inexistente e inativo.
   */
  static final int OPERATOR_REFUSED = 3;

  /** Recusa pelo estado: organização, operador alvo ou primeiro operador. */
  static final int REFUSED = 4;

  /** Falha do banco ou da trilha. Nada foi gravado. */
  static final int WRITE_FAILED = 5;

  /** A ferramenta não subiu. */
  static final int STARTUP_FAILED = 6;

  private ExitCode() {}
}
