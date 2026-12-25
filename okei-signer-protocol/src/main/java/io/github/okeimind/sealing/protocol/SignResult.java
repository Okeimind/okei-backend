package io.github.okeimind.sealing.protocol;

/** Resultado do pedido. A lista é fixa, e só {@link #SIGNED} vem com assinatura. */
public enum SignResult {
  /** Assinado; a assinatura acompanha o código. */
  SIGNED((byte) 1),
  /** Pedido recusado: fora do contrato ou de outro ambiente. Repetir não adianta. */
  REQUEST_REFUSED((byte) 2),
  /** O assinante não conseguiu registrar ou assinar. O mesmo pedido pode ser refeito. */
  UNAVAILABLE((byte) 3);

  private final byte wireValue;

  SignResult(byte wireValue) {
    this.wireValue = wireValue;
  }

  /** Byte do código de resultado na resposta. */
  public byte wireValue() {
    return wireValue;
  }

  static SignResult fromWire(byte value) {
    for (SignResult result : values()) {
      if (result.wireValue == value) {
        return result;
      }
    }
    throw new ProtocolException(ProtocolException.Reason.UNKNOWN_RESULT);
  }
}
