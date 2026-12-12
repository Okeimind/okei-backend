package io.github.okeimind.privacy;

/** Motivo da destruição da chave do signatário, gravado igual nas três lápides. */
public enum DestructionReason {
  /** Fim da retenção. */
  RETENTION("retention"),
  /** Pedido de eliminação do titular, aceito. */
  DATA_SUBJECT("data_subject"),
  /** Expurgo por decisão do controlador. */
  CONTROLLER("controller");

  private final String value;

  DestructionReason(String value) {
    this.value = value;
  }

  /** Valor gravado nas lápides. */
  public String value() {
    return value;
  }

  /** Converte o valor gravado numa lápide. */
  public static DestructionReason fromValue(String value) {
    for (DestructionReason reason : values()) {
      if (reason.value.equals(value)) {
        return reason;
      }
    }
    throw new IllegalArgumentException("unknown destruction reason");
  }
}
