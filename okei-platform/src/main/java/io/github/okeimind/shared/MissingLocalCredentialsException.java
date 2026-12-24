package io.github.okeimind.shared;

/** Falta uma credencial do papel no perfil {@code local}. A mensagem cita nomes, nunca valores. */
public final class MissingLocalCredentialsException extends IllegalStateException {

  private static final long serialVersionUID = 1L;

  MissingLocalCredentialsException(String message) {
    super(message);
  }
}
