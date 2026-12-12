package io.github.okeimind.shared;

/** Chave ou prefixo fora da regra da {@link WormPort}. */
public final class InvalidWormKeyException extends WormException {

  private static final long serialVersionUID = 1L;

  public InvalidWormKeyException() {
    super("invalid WORM key");
  }
}
