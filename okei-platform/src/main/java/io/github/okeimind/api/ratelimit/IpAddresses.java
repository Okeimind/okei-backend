package io.github.okeimind.api.ratelimit;

import java.net.InetAddress;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * Leitura estrita de endereço em texto, sem consulta de nome. IPv4 só com quatro números decimais;
 * IPv6 sem zona. {@code ::ffff:a.b.c.d} vira o IPv4 {@code a.b.c.d}. A porta e os colchetes só
 * valem no que um proxy escreve ({@link #parseForwarded}).
 */
final class IpAddresses {

  private static final String OCTET = "(?:25[0-5]|2[0-4][0-9]|1[0-9]{2}|[1-9]?[0-9])";
  private static final Pattern IPV4 = Pattern.compile(OCTET + "(?:\\." + OCTET + "){3}");

  /** Só os caracteres de um IPv6: colchete, porcentagem e letra fora do hexadecimal não passam. */
  private static final Pattern IPV6_TEXT = Pattern.compile("[0-9A-Fa-f:.]*:[0-9A-Fa-f:.]*");

  private static final Pattern PORT = Pattern.compile(":[0-9]{1,5}");
  private static final int MAX_PORT = 65_535;

  private IpAddresses() {}

  /**
   * O endereço de uma entrada do {@code X-Forwarded-For}, ou nulo quando o texto não é um: além do
   * endereço puro, o IPv4 com porta e o IPv6 entre colchetes, com ou sem porta. A porta é conferida
   * e descartada.
   */
  static @Nullable InetAddress parseForwarded(String text) {
    int close = text.indexOf(']');
    if (text.startsWith("[") && close > 0) {
      String inside = text.substring(1, close);
      String rest = text.substring(close + 1);
      return inside.contains(":") && (rest.isEmpty() || isPort(rest)) ? parse(inside) : null;
    }
    int colon = text.indexOf(':');
    boolean onlyColon = colon >= 0 && colon == text.lastIndexOf(':');
    return onlyColon && isPort(text.substring(colon))
        ? parse(text.substring(0, colon))
        : parse(text);
  }

  private static boolean isPort(String text) {
    return PORT.matcher(text).matches() && Integer.parseInt(text.substring(1)) <= MAX_PORT;
  }

  /** O endereço, ou nulo quando o texto não é um. */
  static @Nullable InetAddress parse(String text) {
    if (!IPV4.matcher(text).matches() && !IPV6_TEXT.matcher(text).matches()) {
      return null;
    }
    try {
      return InetAddress.ofLiteral(text);
    } catch (IllegalArgumentException malformed) {
      return null;
    }
  }
}
