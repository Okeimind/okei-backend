package io.github.okeimind.notifications;

/** Canal por onde uma mensagem sai. */
public enum NotificationChannel {
  EMAIL("email"),
  SMS("sms");

  private final String value;

  NotificationChannel(String value) {
    this.value = value;
  }

  /** Nome do canal no banco, no log e na métrica. */
  public String value() {
    return value;
  }
}
