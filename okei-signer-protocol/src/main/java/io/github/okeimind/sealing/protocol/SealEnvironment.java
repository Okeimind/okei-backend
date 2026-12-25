package io.github.okeimind.sealing.protocol;

/**
 * Ambiente do documento. Cada instância do {@code seal-signer} atende um só. O valor zero, que é o
 * de um campo esquecido, fica com o sandbox.
 */
public enum SealEnvironment {
  SANDBOX((byte) 0, "sandbox"),
  PRODUCTION((byte) 1, "production");

  private final byte wireValue;
  private final String id;

  SealEnvironment(byte wireValue, String id) {
    this.wireValue = wireValue;
    this.id = id;
  }

  /** Byte do campo de ambiente no pedido. */
  public byte wireValue() {
    return wireValue;
  }

  /** Nome usado na configuração, na identidade do canal e na chave do log. */
  public String id() {
    return id;
  }

  static SealEnvironment fromWire(byte value) {
    for (SealEnvironment environment : values()) {
      if (environment.wireValue == value) {
        return environment;
      }
    }
    throw new ProtocolException(ProtocolException.Reason.UNKNOWN_ENVIRONMENT);
  }
}
