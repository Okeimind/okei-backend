package io.github.okeimind.notifications;

import java.util.Objects;

/**
 * Código de uso único que vai na mensagem. O {@link #toString()} não mostra nada dele, e a exceção
 * de um código recusado não o repete.
 */
public final class OneTimeCode {

  private static final int MAX_LENGTH = 64;

  private final String value;

  private OneTimeCode(String value) {
    this.value = value;
  }

  /**
   * @throws IllegalArgumentException se o texto está em branco, passa de 64 caracteres ou tem
   *     caractere de controle ou invisível
   */
  public static OneTimeCode of(String value) {
    Objects.requireNonNull(value, "value");
    if (value.isBlank()
        || value.length() > MAX_LENGTH
        || value.codePoints().anyMatch(OneTimeCode::isInvisible)) {
      throw new IllegalArgumentException(
          "the code must have 1 to " + MAX_LENGTH + " visible characters");
    }
    return new OneTimeCode(value);
  }

  private static boolean isInvisible(int c) {
    return Character.isISOControl(c)
        || Character.getType(c) == Character.FORMAT
        || Character.getType(c) == Character.LINE_SEPARATOR
        || Character.getType(c) == Character.PARAGRAPH_SEPARATOR;
  }

  /** O código em claro, para o texto da mensagem. */
  public String reveal() {
    return value;
  }

  @Override
  public String toString() {
    return "OneTimeCode[hidden]";
  }
}
