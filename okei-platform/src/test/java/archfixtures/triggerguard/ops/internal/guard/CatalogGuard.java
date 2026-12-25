package archfixtures.triggerguard.ops.internal.guard;

import archfixtures.triggerguard.shared.LastSuccessGauge;

/** Conforme: lê só o catálogo, compara com a lista fixa e publica o gauge. */
public class CatalogGuard {

  static final String SQL =
      "SELECT t.tgname FROM pg_catalog.pg_trigger t JOIN pg_catalog.pg_class c ON true";

  private final LastSuccessGauge gauge = new LastSuccessGauge();

  public String verify() {
    gauge.concluded();
    return MainTriggers.TRIGGERS.isEmpty() ? "" : SQL;
  }
}
