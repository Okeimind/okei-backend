package io.github.okeimind.sealing.protocol;

/**
 * Mensagem fora do contrato. A mensagem da exceção vem de uma lista fixa e nunca traz bytes do que
 * foi recebido; a exceção não tem causa.
 */
public final class ProtocolException extends RuntimeException {

  private static final long serialVersionUID = 1L;

  /** Motivo da recusa. */
  public enum Reason {
    WRONG_LENGTH("message does not have the fixed length"),
    UNKNOWN_VERSION("unknown protocol version"),
    UNKNOWN_ALGORITHM("unknown algorithm"),
    UNKNOWN_ENVIRONMENT("unknown environment"),
    UNKNOWN_RESULT("unknown result code"),
    INVALID_SIGNATURE_LENGTH("signature length is out of bounds");

    private final String text;

    Reason(String text) {
      this.text = text;
    }
  }

  private final Reason reason;

  ProtocolException(Reason reason) {
    super(reason.text);
    this.reason = reason;
  }

  public Reason reason() {
    return reason;
  }
}
