package io.github.okeimind.shared;

/** Modo de bloqueio de um objeto ou do padrão de um bucket da WORM, como o provedor reporta. */
public enum WormLockMode {
  /** Ninguém apaga a versão nem encurta a retenção antes do fim, nem a administração da conta. */
  COMPLIANCE("compliance"),
  /** Quem tem a permissão de contornar o bloqueio apaga a versão ou encurta a retenção. */
  GOVERNANCE("governance"),
  /** Sem bloqueio de objeto. */
  NONE("none"),
  /**
   * Bloqueio simulado pelo adaptador local, com a regra no código. Só vale no modo local ({@link
   * LocalEnvironmentGuard#isLocalMode}).
   */
  SIMULATED("simulated");

  private final String value;

  WormLockMode(String value) {
    this.value = value;
  }

  /** Nome do modo nas mensagens e no log. */
  public String value() {
    return value;
  }
}
