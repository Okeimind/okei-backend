package io.github.okeimind.audit.anchor;

/** Motivo da parada persistente da âncora, conjunto fechado, com o valor gravado no banco. */
public enum HaltReason {
  /**
   * O último checkpoint do banco difere do objeto da mesma chave, ou o anterior do objeto que falta
   * no banco não confere com o último do banco.
   */
  CHECKPOINT_DIFFERS("checkpoint_differs"),
  /** Faltam no banco dois ou mais checkpoints do fim da WORM. */
  CHECKPOINTS_MISSING("checkpoints_missing"),
  /** O banco tem checkpoint que a WORM não tem. */
  DATABASE_AHEAD("database_ahead"),
  /** Folha do checkpoint regravado da WORM diferente do hash gravado do evento no seq dela. */
  RESTORED_LEAF_MISMATCH("restored_leaf_mismatch"),
  /** Chave de checkpoint com mais de uma versão na WORM. */
  EXTRA_VERSION("extra_version"),
  /** Chave ou objeto da WORM fora do formato do checkpoint. */
  WORM_OBJECT_INVALID("worm_object_invalid");

  private final String value;

  HaltReason(String value) {
    this.value = value;
  }

  /** Valor gravado em {@code audit_anchor_halt.reason}. */
  public String value() {
    return value;
  }

  /** O alerta que a parada emite. */
  public AnchorAlert alert() {
    return this == EXTRA_VERSION ? AnchorAlert.EXTRA_VERSION : AnchorAlert.DIVERGENCE;
  }

  static HaltReason of(String value) {
    for (HaltReason reason : values()) {
      if (reason.value.equals(value)) {
        return reason;
      }
    }
    throw new IllegalArgumentException("unknown halt reason");
  }
}
