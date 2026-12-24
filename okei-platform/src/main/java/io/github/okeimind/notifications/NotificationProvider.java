package io.github.okeimind.notifications;

/**
 * Adaptador que aceitou ou recusou a mensagem. O nome é nosso e não diz qual empresa entrega: junto
 * do identificador da mensagem, ele acha a notificação de um recibo.
 */
public enum NotificationProvider {
  /** Sinks do ambiente local, que entregam ao Mailpit. */
  LOCAL_SINK("local_sink"),
  /** Sink do ambiente de integração, que entrega na caixa de teste dele. */
  INTEGRATION_SINK("integration_sink");

  private final String value;

  NotificationProvider(String value) {
    this.value = value;
  }

  /** Nome do adaptador no banco e no log. */
  public String value() {
    return value;
  }
}
