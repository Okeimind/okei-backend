package io.github.okeimind.notifications;

/** Tipo de mensagem. Cada tipo tem um modelo por canal, com a lista fixa dos parâmetros dele. */
public enum NotificationType {
  /** Código de uso único do signatário. */
  OTP("otp");

  private final String value;

  NotificationType(String value) {
    this.value = value;
  }

  /** Nome do tipo no banco e no log. */
  public String value() {
    return value;
  }
}
