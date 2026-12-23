package io.github.okeimind.shared;

/**
 * Ambiente de um bucket da WORM. Cada ambiente tem o próprio bucket, com a própria configuração de
 * bloqueio e a própria retenção; a chave de um objeto traz o ambiente no segundo segmento ({@code
 * checkpoints/production/...}).
 */
public enum WormEnvironment {
  PRODUCTION("production"),
  SANDBOX("sandbox");

  private final String value;

  WormEnvironment(String value) {
    this.value = value;
  }

  /** Nome do ambiente nas chaves, na configuração e nas mensagens. */
  public String value() {
    return value;
  }
}
