package io.github.okeimind.shared;

/**
 * O ambiente pedido não tem TSA configurada. A porta falha fechado: nunca usa a configuração do
 * outro ambiente.
 */
public final class TimestampNotConfiguredException extends TimestampException {

  private static final long serialVersionUID = 1L;

  public static final String REASON = "not_configured";

  public TimestampNotConfiguredException(TimestampEnvironment environment) {
    super(environment, REASON, "No TSA configured");
  }

  @Override
  public boolean retryable() {
    return false;
  }
}
