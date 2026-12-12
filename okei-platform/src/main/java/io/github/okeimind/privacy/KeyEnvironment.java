package io.github.okeimind.privacy;

/**
 * Ambiente do tenant dono da chave do signatário. É diferente de {@code okei.environment}, que diz
 * onde a aplicação roda. O código de um byte entra na AAD do embrulho e nunca muda.
 */
public enum KeyEnvironment {
  PRODUCTION("production", (byte) 0x01),
  SANDBOX("sandbox", (byte) 0x02);

  private final String value;
  private final byte code;

  KeyEnvironment(String value, byte code) {
    this.value = value;
    this.code = code;
  }

  /** Valor gravado na coluna {@code environment}. */
  public String value() {
    return value;
  }

  /** Byte do ambiente na AAD do embrulho. */
  public byte code() {
    return code;
  }

  /** Converte o valor da coluna {@code environment}. */
  public static KeyEnvironment fromValue(String value) {
    for (KeyEnvironment environment : values()) {
      if (environment.value.equals(value)) {
        return environment;
      }
    }
    throw new IllegalArgumentException("unknown key environment");
  }
}
