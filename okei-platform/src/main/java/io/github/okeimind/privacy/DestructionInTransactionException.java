package io.github.okeimind.privacy;

/**
 * A destruição foi chamada com transação do banco principal ativa na thread. Ela abre as próprias
 * transações, e o passo 2 precisa de {@code COMMIT} antes do keystore; dentro da transação de quem
 * chama, o principal confirmaria depois do keystore. Nada é gravado.
 */
public final class DestructionInTransactionException extends KeyDestructionException {

  private static final long serialVersionUID = 1L;

  public DestructionInTransactionException() {
    super("key destruction refused: call it outside any transaction of the main database");
  }
}
