package io.github.okeimind.api.ratelimit;

import java.net.InetAddress;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * Leitura estrita de endereço em texto, sem consulta de nome. IPv4 só com quatro números decimais;
 * IPv6 sem colchetes, sem porta e sem zona. {@code ::ffff:a.b.c.d} vira o IPv4 {@code a.b.c.d}.
 */
final class IpAddresses {

  private static final String OCTET = "(?:25[0-5]|2[0-4][0-9]|1[0-9]{2}|[1-9]?[0-9])";
  private static final Pattern IPV4 = Pattern.compile(OCTET + "(?:\\." + OCTET + "){3}");

  /** Só os caracteres de um IPv6: colchete, porcentagem e letra fora do hexadecimal não passam. */
  private static final Pattern IPV6_TEXT = Pattern.compile("[0-9A-Fa-f:.]*:[0-9A-Fa-f:.]*");

  private IpAddresses() {}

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
