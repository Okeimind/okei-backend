package io.github.okeimind.privacy;

/**
 * A WORM não aceitou a lápide, e a destruição não começou: nada foi gravado no principal nem no
 * keystore, e a chave continua abrindo. Repetir a destruição com a WORM de volta conclui.
 */
public final class KeyDestructionPendingException extends KeyDestructionException {

  private static final long serialVersionUID = 1L;

  public KeyDestructionPendingException() {
    super("key destruction pending: the WORM did not accept the tombstone; repeat the destruction");
  }
}
