package io.github.okeimind.shared;

/** Falha da WORM. A mensagem não traz a chave nem o conteúdo do objeto. */
public class WormException extends RuntimeException {

  private static final long serialVersionUID = 1L;

  public WormException(String message) {
    super(message);
  }

  public WormException(String message, Throwable cause) {
    super(message, cause);
  }
}
