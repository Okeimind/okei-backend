package io.github.okeimind.shared.outbound;

import io.github.okeimind.shared.outbound.RefusedUrlException.Reason;
import java.net.IDN;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * URL de saída lida de forma estrita, sem rede. É a única entrada do {@link OutboundHttp}.
 *
 * <p>Aceita {@code https}, com host em nome de domínio (convertido para ASCII, em minúsculas e sem
 * o ponto final) e porta da lista. Recusa usuário e senha, fragmento, controle, espaço e barra
 * invertida, nome reservado e IP em qualquer forma: o leitor não pergunta ao {@code InetAddress} o
 * que o host é, porque ele aceita formas curtas, decimais e octais. Host cujo último rótulo é um
 * número, decimal ou hexadecimal, é IP; nenhum domínio de topo é numérico. Host que o {@link URI}
 * não reconhece, como o de último rótulo começado por dígito, também é recusado.
 *
 * <p>Com o loopback liberado, no modo local, aceita também {@code localhost}, {@code 127.a.b.c} e
 * {@code [::1]}, em qualquer porta e por {@code http}.
 *
 * <p>A leitura é só sintaxe. Para onde o nome resolve é conferido a cada conexão.
 */
public final class OutboundUrl {

  private static final Pattern SHAPE =
      Pattern.compile("([A-Za-z][A-Za-z0-9+.-]*)://([^/?]*)((?:/[^?]*)?(?:\\?.*)?)");
  private static final Pattern LABEL = Pattern.compile("[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?");
  private static final Pattern NUMERIC_LABEL = Pattern.compile("[0-9]+|0x[0-9a-f]*");
  private static final Pattern PORT = Pattern.compile("[1-9][0-9]{0,4}");
  private static final Pattern LOOPBACK_IPV4 =
      Pattern.compile("127(\\.(0|[1-9][0-9]?|1[0-9]{2}|2[0-4][0-9]|25[0-5])){3}");
  private static final String LOOPBACK_IPV6 = "[::1]";
  private static final String LOCALHOST = "localhost";
  private static final int MAX_HOST = 253;

  /** Nomes que não existem na internet pública. */
  private static final List<String> RESERVED_SUFFIXES =
      List.of(".localhost", ".internal", ".local", ".test", ".invalid");

  private final URI uri;
  private final String host;
  private final int port;

  private OutboundUrl(URI uri, String host, int port) {
    this.uri = uri;
    this.host = host;
    this.port = port;
  }

  /**
   * Lê a URL.
   *
   * @throws RefusedUrlException com o motivo, se a URL não é aceita
   */
  public static OutboundUrl read(String text, OutboundRules rules) {
    return read(text, rules, false);
  }

  /** Como {@link #read(String, OutboundRules)}, em qualquer porta válida. */
  static OutboundUrl readOnAnyPort(String text, OutboundRules rules) {
    return read(text, rules, true);
  }

  private static OutboundUrl read(String text, OutboundRules rules, boolean anyPort) {
    if (text.length() > rules.maxUrlLength()) {
      throw new RefusedUrlException(Reason.TOO_LONG);
    }
    if (text.codePoints().anyMatch(OutboundUrl::isIllegal)) {
      throw new RefusedUrlException(Reason.ILLEGAL_CHARACTER);
    }
    if (text.indexOf('#') >= 0) {
      throw new RefusedUrlException(Reason.FRAGMENT);
    }
    Matcher shape = SHAPE.matcher(text);
    if (!shape.matches()) {
      throw new RefusedUrlException(Reason.MALFORMED);
    }
    String scheme = shape.group(1).toLowerCase(Locale.ROOT);
    String authority = shape.group(2);
    String rest = shape.group(3);
    if (authority.indexOf('@') >= 0) {
      throw new RefusedUrlException(Reason.USER_INFO);
    }
    boolean https = scheme.equals("https");
    if (!https && !(scheme.equals("http") && rules.loopback())) {
      throw new RefusedUrlException(Reason.SCHEME);
    }
    if (rest.chars().anyMatch(c -> c > 0x7e)) {
      throw new RefusedUrlException(Reason.ILLEGAL_CHARACTER);
    }

    int bracket = authority.lastIndexOf(']');
    int colon = authority.indexOf(':', Math.max(bracket, 0));
    String host = readHost(colon < 0 ? authority : authority.substring(0, colon), rules);
    boolean loopback = rules.loopback() && isLoopbackHost(host);
    if (!https && !loopback) {
      throw new RefusedUrlException(Reason.SCHEME);
    }
    int defaultPort = https ? 443 : 80;
    int port = colon < 0 ? defaultPort : readPort(authority.substring(colon + 1));
    // Com o loopback liberado, o nome pode resolver para ele em qualquer porta; quem confere é a
    // guarda da conexão, que só aceita porta fora da lista no loopback.
    if (!anyPort && !rules.loopback() && !rules.ports().contains(port)) {
      throw new RefusedUrlException(Reason.PORT);
    }
    try {
      URI uri = new URI(scheme + "://" + host + (port == defaultPort ? "" : ":" + port) + rest);
      if (!host.equals(uri.getHost())) {
        throw new RefusedUrlException(Reason.HOST);
      }
      return new OutboundUrl(uri, host, port);
    } catch (URISyntaxException e) {
      throw new RefusedUrlException(Reason.MALFORMED);
    }
  }

  private static String readHost(String text, OutboundRules rules) {
    if (text.startsWith("[")) {
      if (rules.loopback() && text.equals(LOOPBACK_IPV6)) {
        return text;
      }
      throw new RefusedUrlException(Reason.IP_LITERAL);
    }
    String host;
    try {
      // A conversão também leva dígito e ponto de largura total para o ASCII; por isso vem antes
      // da conferência de IP.
      host = IDN.toASCII(text).toLowerCase(Locale.ROOT);
    } catch (IllegalArgumentException e) {
      throw new RefusedUrlException(Reason.HOST);
    }
    if (host.endsWith(".")) {
      host = host.substring(0, host.length() - 1);
    }
    List<String> labels = List.of(host.split("\\.", -1));
    if (NUMERIC_LABEL.matcher(labels.getLast()).matches()) {
      if (rules.loopback() && LOOPBACK_IPV4.matcher(host).matches()) {
        return host;
      }
      throw new RefusedUrlException(Reason.IP_LITERAL);
    }
    if (host.length() > MAX_HOST
        || !labels.stream().allMatch(label -> LABEL.matcher(label).matches())) {
      throw new RefusedUrlException(Reason.HOST);
    }
    if (host.equals(LOCALHOST)) {
      if (rules.loopback()) {
        return host;
      }
      throw new RefusedUrlException(Reason.RESERVED_NAME);
    }
    if (!rules.localMode() && RESERVED_SUFFIXES.stream().anyMatch(host::endsWith)) {
      throw new RefusedUrlException(Reason.RESERVED_NAME);
    }
    // Nome de um rótulo só depende do domínio de busca da máquina e aponta para a rede dela.
    if (labels.size() < 2) {
      throw new RefusedUrlException(Reason.HOST);
    }
    return host;
  }

  private static int readPort(String text) {
    if (!PORT.matcher(text).matches() || Integer.parseInt(text) > 65_535) {
      throw new RefusedUrlException(Reason.PORT);
    }
    return Integer.parseInt(text);
  }

  private static boolean isLoopbackHost(String host) {
    return host.equals(LOCALHOST)
        || host.equals(LOOPBACK_IPV6)
        || LOOPBACK_IPV4.matcher(host).matches();
  }

  /** Controle, espaço de qualquer tipo, caractere invisível de formatação e barra invertida. */
  private static boolean isIllegal(int c) {
    int type = Character.getType(c);
    return c == '\\'
        || c == ' '
        || Character.isISOControl(c)
        || Character.isSpaceChar(c)
        || type == Character.FORMAT
        || type == Character.SURROGATE
        || type == Character.UNASSIGNED;
  }

  /**
   * A URL normalizada, sempre com host. Pode levar segredo no caminho e na consulta: não vai para
   * log.
   */
  public URI toUri() {
    return uri;
  }

  public boolean https() {
    return "https".equals(uri.getScheme());
  }

  String host() {
    return host;
  }

  int port() {
    return port;
  }

  /** Sem a URL. */
  @Override
  public String toString() {
    return "OutboundUrl[hidden]";
  }
}
