package io.github.okeimind.audit.anchor;

/**
 * Alertas da âncora, conjunto fechado: os valores do rótulo {@code alert} do contador {@code
 * okei.anchor.alerts}.
 */
public enum AnchorAlert {
  /** Intervalo entre carimbos consecutivos acima do limite; disparado pela conferência diária. */
  GAP("anchor_gap"),
  /** Banco e WORM divergem, ou o checkpoint regravado da WORM não confere com os eventos. */
  DIVERGENCE("anchor_divergence"),
  /** Chave de checkpoint com mais de uma versão na WORM. */
  EXTRA_VERSION("anchor_extra_version"),
  /** Checkpoint regravado no banco a partir do objeto da WORM. */
  RESTORED_FROM_WORM("anchor_restored_from_worm");

  private final String value;

  AnchorAlert(String value) {
    this.value = value;
  }

  /** Nome do alerta na métrica e no log. */
  public String value() {
    return value;
  }
}
