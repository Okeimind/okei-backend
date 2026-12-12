package io.github.okeimind.shared;

/** A chave já tem objeto na WORM; a gravação foi recusada e o primeiro conteúdo ficou. */
public final class WormObjectExistsException extends WormException {

  private static final long serialVersionUID = 1L;

  public WormObjectExistsException() {
    super("WORM object already exists; overwrite refused");
  }
}
