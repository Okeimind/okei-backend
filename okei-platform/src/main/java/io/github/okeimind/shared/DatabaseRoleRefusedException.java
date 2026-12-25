package io.github.okeimind.shared;

/**
 * Subida recusada pela conferência do papel de conexão. A mensagem traz só nomes de papel, de
 * atributo e de propriedade e o {@code SQLSTATE}, e a exceção do driver nunca vai como causa: ela
 * pode trazer o usuário, o endereço e o nome do banco.
 */
public final class DatabaseRoleRefusedException extends IllegalStateException {

  private static final long serialVersionUID = 1L;

  DatabaseRoleRefusedException(String reason) {
    super("Refusing to start: " + reason);
  }
}
