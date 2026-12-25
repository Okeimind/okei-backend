package io.github.okeimind.notifications;

/** Estado com que uma notificação nasce, depois da resposta do provedor. */
public enum NotificationStatus {
  /** O provedor aceitou a mensagem. */
  SENT("sent"),
  /** O provedor recusou a mensagem em definitivo. */
  FAILED("failed");

  private final String value;

  NotificationStatus(String value) {
    this.value = value;
  }

  /** Nome do estado no banco, no log e na consulta. */
  public String value() {
    return value;
  }
}
