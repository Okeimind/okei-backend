package io.github.okeimind.privacy;

/**
 * Falha da destruição de chave. A mensagem não traz dado pessoal nem material de chave, e nenhuma
 * causa é anexada.
 */
public abstract sealed class KeyDestructionException extends RuntimeException
    permits KeyDestructionPendingException, DestructionInTransactionException {

  private static final long serialVersionUID = 1L;

  KeyDestructionException(String message) {
    super(message);
  }
}
