package io.github.okeimind.shared;

/**
 * Ambiente do carimbo do tempo. Cada ambiente tem a própria TSA, as próprias âncoras de confiança e
 * as próprias credenciais; um carimbo pedido em um ambiente nunca é conferido com a configuração do
 * outro.
 */
public enum TimestampEnvironment {
  PRODUCTION("production"),
  SANDBOX("sandbox");

  private final String value;

  TimestampEnvironment(String value) {
    this.value = value;
  }

  /** Nome do ambiente na configuração ({@code okei.tsa.<valor>.*}) e nas métricas. */
  public String value() {
    return value;
  }
}
