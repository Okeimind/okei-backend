package io.github.okeimind.api.contract;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Conteúdo que não pode sair nos documentos públicos da API. Cada problema diz a linha e o que foi
 * achado, sem repetir o valor.
 */
final class PublicDocs {

  private static final Pattern TRACE =
      Pattern.compile("\\bOKEI-\\d|\\b(?:FR|NFR|CON|DP|ADR|OQ|ARCH)-|\\bCRIT-?\\d");
  private static final Pattern API_KEY = Pattern.compile("ak_(?:live|test)_[A-Za-z0-9]");
  private static final Pattern JWT =
      Pattern.compile("\\beyJ[A-Za-z0-9_-]{5,}\\.[A-Za-z0-9_-]{5,}(?:\\.[A-Za-z0-9_-]*)?");
  private static final Pattern EMAIL =
      Pattern.compile("[A-Za-z0-9._%+-]+@([A-Za-z0-9-]+(?:\\.[A-Za-z0-9-]+)+)");
  private static final Pattern DASH = Pattern.compile("[\\u2013\\u2014]");
  private static final Pattern IPV4 =
      Pattern.compile("(?<![\\d.])\\d{1,3}(?:\\.\\d{1,3}){3}(?![\\d.]*\\d)");
  private static final Pattern IPV6 =
      Pattern.compile("(?<![0-9A-Fa-f:.])[0-9A-Fa-f]*:[0-9A-Fa-f:]*:[0-9A-Fa-f:.]*");

  /** Faixas reservadas para documentação. */
  private static final Pattern DOCUMENTATION_IPV4 =
      Pattern.compile("(?:192\\.0\\.2|198\\.51\\.100|203\\.0\\.113)\\..*");

  private PublicDocs() {}

  static List<String> problems(String text) {
    List<String> problems = new ArrayList<>();
    int number = 0;
    for (String line : text.lines().toList()) {
      number++;
      for (String found : inLine(line)) {
        problems.add("line " + number + ": " + found);
      }
    }
    return problems;
  }

  private static List<String> inLine(String line) {
    List<String> found = new ArrayList<>();
    if (TRACE.matcher(line).find()) {
      found.add("internal identifier");
    }
    if (API_KEY.matcher(line).find()) {
      found.add("api key");
    }
    if (JWT.matcher(line).find()) {
      found.add("token");
    }
    if (DASH.matcher(line).find()) {
      found.add("dash");
    }
    Matcher email = EMAIL.matcher(line);
    while (email.find()) {
      if (!fictitious(email.group(1).toLowerCase(Locale.ROOT))) {
        found.add("e-mail outside example.com and .test");
      }
    }
    Matcher four = IPV4.matcher(line);
    while (four.find()) {
      if (!DOCUMENTATION_IPV4.matcher(four.group()).matches()) {
        found.add("IP address outside the documentation ranges");
      }
    }
    Matcher six = IPV6.matcher(line);
    while (six.find()) {
      if (isRealIpv6(six.group())) {
        found.add("IP address outside the documentation ranges");
      }
    }
    return found;
  }

  private static boolean fictitious(String domain) {
    return domain.equals("example.com")
        || domain.endsWith(".example.com")
        || domain.endsWith(".test");
  }

  /** Hora do dia também tem dois pontos: só conta o que é um endereço de verdade. */
  private static boolean isRealIpv6(String text) {
    try {
      InetAddress address = Inet6Address.ofLiteral(text);
      byte[] bytes = address.getAddress();
      return address instanceof Inet4Address
          || !(bytes[0] == 0x20 && bytes[1] == 0x01 && bytes[2] == 0x0d && bytes[3] == (byte) 0xb8);
    } catch (IllegalArgumentException notAnAddress) {
      return false;
    }
  }
}
