package io.github.okeimind.shared;

/**
 * Subida recusada pela conferência dos prazos do banco. A mensagem traz o nome do pool e o das
 * propriedades, e nunca o valor de um prazo, o endereço nem a exceção do driver.
 */
public final class DatabaseTimeoutsRefusedException extends IllegalStateException {

  private static final long serialVersionUID = 1L;

  DatabaseTimeoutsRefusedException(String reason) {
    super("Refusing to start: " + reason);
  }
}
