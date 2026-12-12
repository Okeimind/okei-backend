package io.github.okeimind.privacy;

/** Falha do KMS. A mensagem nunca traz bytes de chave, de embrulho nem de contexto. */
public final class KmsException extends RuntimeException {

  private static final long serialVersionUID = 1L;

  public KmsException(String message) {
    super(message);
  }
}
