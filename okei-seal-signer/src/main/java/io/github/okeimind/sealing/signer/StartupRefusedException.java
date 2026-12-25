package io.github.okeimind.sealing.signer;

/**
 * O processo recusa subir. A mensagem diz a propriedade ou a regra, nunca o valor, o caminho nem
 * bytes do que foi lido; a exceção não tem causa.
 */
public final class StartupRefusedException extends RuntimeException {

  private static final long serialVersionUID = 1L;

  StartupRefusedException(String reason) {
    super("Refusing to start: " + reason);
  }
}
