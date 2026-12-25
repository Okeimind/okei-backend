package io.github.okeimind.notifications;

import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Endereço de e-mail ou telefone de quem recebe a mensagem. Existe em memória durante o envio.
 *
 * <p>O {@link #toString()} mostra só a forma mascarada, e nenhuma exceção desta classe repete o
 * valor recebido. Só {@link #reveal()} devolve o destino em claro; quem o chama responde por ele.
 *
 * <p>O endereço pode ter letra fora do ASCII, mas nenhuma mensagem sai para ele: a montagem do
 * texto, igual em todo adaptador, o recusa em definitivo.
 */
public final class Destination {

  private static final int MAX_EMAIL_LENGTH = 320;

  /**
   * Uma arroba só, com texto dos dois lados e ponto no domínio. Fora espaço, controle, caractere
   * invisível e os sinais que separam ou nomeiam destinatários num cabeçalho de e-mail: um destino
   * é sempre um destinatário só. O último rótulo do domínio tem até 63 caracteres, o teto do DNS, o
   * que também limita a forma mascarada.
   */
  private static final Pattern EMAIL =
      Pattern.compile(
          "[^\\s\\p{C}\\p{Z}@<>()\\[\\],;:\\\\\"]+@[^\\s\\p{C}\\p{Z}@<>()\\[\\],;:\\\\\"]+"
              + "\\.[^\\s\\p{C}\\p{Z}@<>()\\[\\],;:\\\\\".]{1,63}");

  /** E.164. */
  private static final Pattern PHONE = Pattern.compile("\\+[1-9][0-9]{7,14}");

  private static final String HIDDEN = "***";
  private static final int VISIBLE_DIGITS = 2;

  private final NotificationChannel channel;
  private final String value;
  private final String masked;

  private Destination(NotificationChannel channel, String value, String masked) {
    this.channel = channel;
    this.value = value;
    this.masked = masked;
  }

  /**
   * @throws IllegalArgumentException se o texto não é um endereço só, sem repetir o valor
   */
  public static Destination email(String address) {
    Objects.requireNonNull(address, "address");
    if (address.length() > MAX_EMAIL_LENGTH || !EMAIL.matcher(address).matches()) {
      throw new IllegalArgumentException("the destination is not a single e-mail address");
    }
    return new Destination(NotificationChannel.EMAIL, address, maskEmail(address));
  }

  /**
   * @throws IllegalArgumentException se o texto não é um telefone E.164, sem repetir o valor
   */
  public static Destination phone(String number) {
    Objects.requireNonNull(number, "number");
    if (!PHONE.matcher(number).matches()) {
      throw new IllegalArgumentException("the destination is not an E.164 phone number");
    }
    return new Destination(
        NotificationChannel.SMS,
        number,
        HIDDEN + number.substring(number.length() - VISIBLE_DIGITS));
  }

  /** Primeira letra e domínio de topo, quando são ASCII: {@code a***@***.com}. */
  private static String maskEmail(String address) {
    String first = address.substring(0, 1);
    String topLevelDomain = address.substring(address.lastIndexOf('.') + 1);
    return (isVisibleAscii(first) ? first : "")
        + HIDDEN
        + "@"
        + HIDDEN
        + (isVisibleAscii(topLevelDomain) ? "." + topLevelDomain : "");
  }

  private static boolean isVisibleAscii(String text) {
    return text.chars().allMatch(c -> c > ' ' && c < 0x7F);
  }

  public NotificationChannel channel() {
    return channel;
  }

  /** Forma mascarada, em ASCII visível, a única que vai ao banco. */
  public String masked() {
    return masked;
  }

  /** O destino em claro, para o adaptador que entrega a mensagem. */
  public String reveal() {
    return value;
  }

  @Override
  public String toString() {
    return "Destination[" + masked + "]";
  }
}
