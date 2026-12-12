package io.github.okeimind.shared.adapters.tsa;

import io.github.okeimind.shared.TimestampEnvironment;
import java.io.IOException;
import java.io.InputStream;
import java.net.IDN;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.TrustAnchor;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import org.bouncycastle.asn1.ASN1ObjectIdentifier;
import org.jspecify.annotations.Nullable;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.core.io.Resource;
import org.springframework.core.io.ResourceLoader;

/**
 * TSA de um ambiente, lida e conferida a partir de {@link TsaProperties.Endpoint}.
 *
 * <p>Regras da URL: absoluta, {@code http} ou {@code https}, com host e sem usuário e senha na
 * própria URL. No modo local (perfil {@code local} ou {@code test} ativo e, junto, {@code
 * okei.environment} {@code local} ou {@code test}; ver {@code LocalEnvironmentGuard.isLocalMode}),
 * {@code http} vale só no loopback e sem credencial. Fora dele, só {@code https}, e o host não pode
 * ser nem resolver para um endereço interno ({@link #isInternal}); host que não resolve também é
 * recusado. As mensagens de erro nunca trazem a URL nem as credenciais.
 */
final class TsaEndpoint {

  private static final Pattern OID = Pattern.compile("[0-2](\\.(0|[1-9][0-9]*))+");
  private static final String OPTIONAL_PREFIX = "optional:";

  private final TimestampEnvironment environment;
  private final URI url;
  private final Set<TrustAnchor> trustAnchors;
  private final @Nullable String authorization;
  private final @Nullable ASN1ObjectIdentifier acceptedPolicy;

  private TsaEndpoint(
      TimestampEnvironment environment,
      URI url,
      Set<TrustAnchor> trustAnchors,
      @Nullable String authorization,
      @Nullable ASN1ObjectIdentifier acceptedPolicy) {
    this.environment = environment;
    this.url = url;
    this.trustAnchors = Set.copyOf(trustAnchors);
    this.authorization = authorization;
    this.acceptedPolicy = acceptedPolicy;
  }

  /**
   * Lê a configuração do ambiente. Devolve {@code null} quando o ambiente não tem URL nem nenhum
   * outro valor configurado.
   *
   * @param localOrTest se a aplicação está no modo local ({@link
   *     io.github.okeimind.shared.LocalEnvironmentGuard#isLocalMode}): perfil {@code local} ou
   *     {@code test} ativo e, junto, {@code okei.environment} {@code local} ou {@code test}
   * @param resolver resolução de nomes, para a guarda fora do modo local
   * @throws IllegalStateException com mensagem sem valores configurados, se a configuração não vale
   */
  static @Nullable TsaEndpoint read(
      TimestampEnvironment environment,
      TsaProperties.@Nullable Endpoint properties,
      boolean localOrTest,
      Resolver resolver) {
    return read(environment, properties, localOrTest, resolver, new DefaultResourceLoader());
  }

  static @Nullable TsaEndpoint read(
      TimestampEnvironment environment,
      TsaProperties.@Nullable Endpoint properties,
      boolean localOrTest,
      Resolver resolver,
      ResourceLoader resources) {
    String prefix = "okei.tsa." + environment.value();
    if (properties == null || isEmpty(properties)) {
      return null;
    }
    if (properties.url() == null || properties.url().isBlank()) {
      throw new IllegalStateException(prefix + ".url is required");
    }
    URI url = parseUrl(prefix, properties.url());
    boolean https = "https".equals(url.getScheme());
    boolean hasUser = properties.username() != null && !properties.username().isEmpty();
    boolean hasPassword = properties.password() != null && !properties.password().isEmpty();
    if (hasUser != hasPassword) {
      throw new IllegalStateException(prefix + ".username and .password go together");
    }
    if (hasUser && !https) {
      throw new IllegalStateException(prefix + ": credentials are sent only over https");
    }
    if (hasUser && properties.username().contains(":")) {
      throw new IllegalStateException(prefix + ".username must not contain ':'");
    }
    checkHost(prefix, url, https, localOrTest, resolver);

    Set<TrustAnchor> anchors = readAnchors(prefix, properties.trustAnchors(), resources);
    String authorization =
        hasUser
            ? "Basic "
                + Base64.getEncoder()
                    .encodeToString(
                        (properties.username() + ":" + properties.password())
                            .getBytes(StandardCharsets.UTF_8))
            : null;
    ASN1ObjectIdentifier policy = null;
    if (properties.acceptedPolicy() != null && !properties.acceptedPolicy().isBlank()) {
      if (!OID.matcher(properties.acceptedPolicy()).matches()) {
        throw new IllegalStateException(prefix + ".accepted-policy must be an OID");
      }
      policy = new ASN1ObjectIdentifier(properties.acceptedPolicy());
    }
    return new TsaEndpoint(environment, url, anchors, authorization, policy);
  }

  TimestampEnvironment environment() {
    return environment;
  }

  URI url() {
    return url;
  }

  Set<TrustAnchor> trustAnchors() {
    return trustAnchors;
  }

  /** Valor do cabeçalho {@code Authorization}, ou {@code null} sem credencial. */
  @Nullable String authorization() {
    return authorization;
  }

  @Nullable ASN1ObjectIdentifier acceptedPolicy() {
    return acceptedPolicy;
  }

  boolean https() {
    return "https".equals(url.getScheme());
  }

  /** Sem a URL e sem a credencial. */
  @Override
  public String toString() {
    return "TsaEndpoint[environment="
        + environment.value()
        + ", anchors="
        + trustAnchors.size()
        + ", credentials="
        + (authorization != null)
        + "]";
  }

  private static boolean isEmpty(TsaProperties.Endpoint properties) {
    return (properties.url() == null || properties.url().isBlank())
        && properties.trustAnchors().isEmpty()
        && properties.username() == null
        && properties.password() == null
        && properties.acceptedPolicy() == null;
  }

  private static URI parseUrl(String prefix, String value) {
    URI url;
    try {
      url = new URI(value.strip());
    } catch (URISyntaxException e) {
      throw new IllegalStateException(prefix + ".url is not a valid URL");
    }
    String scheme = url.getScheme() == null ? "" : url.getScheme().toLowerCase(Locale.ROOT);
    if (!url.isAbsolute() || !Set.of("http", "https").contains(scheme)) {
      throw new IllegalStateException(prefix + ".url must be an http or https URL");
    }
    String authority = url.getRawAuthority();
    if (url.getRawUserInfo() != null || authority != null && authority.contains("@")) {
      throw new IllegalStateException(
          prefix + ".url must not carry credentials; use .username and .password");
    }
    if (url.getHost() == null || url.getHost().isBlank()) {
      throw new IllegalStateException(prefix + ".url must have a host");
    }
    if (url.getRawFragment() != null) {
      throw new IllegalStateException(prefix + ".url must not have a fragment");
    }
    return url;
  }

  private static void checkHost(
      String prefix, URI url, boolean https, boolean localOrTest, Resolver resolver) {
    String host = hostOf(url);
    if (localOrTest) {
      if (!https && !isLoopbackName(host, resolver)) {
        throw new IllegalStateException(
            prefix + ".url: http is accepted only on the loopback address");
      }
      return;
    }
    if (!https) {
      throw new IllegalStateException(
          prefix + ".url must use https outside the local and test environments");
    }
    if (host.equals("localhost") || host.endsWith(".localhost")) {
      throw new IllegalStateException(
          prefix + ".url must not point to a loopback, link-local or private address");
    }
    List<InetAddress> addresses;
    try {
      addresses = resolver.resolve(host);
    } catch (UnknownHostException e) {
      throw new IllegalStateException(prefix + ".url host could not be resolved");
    }
    if (addresses.isEmpty() || addresses.stream().anyMatch(TsaEndpoint::isInternal)) {
      throw new IllegalStateException(
          prefix + ".url must not point to a loopback, link-local or private address");
    }
  }

  private static String hostOf(URI url) {
    String host = url.getHost();
    if (host.startsWith("[") && host.endsWith("]")) {
      host = host.substring(1, host.length() - 1);
    }
    return IDN.toASCII(host).toLowerCase(Locale.ROOT);
  }

  private static boolean isLoopbackName(String host, Resolver resolver) {
    if (host.equals("localhost")) {
      return true;
    }
    if (!isIpLiteral(host)) {
      return false;
    }
    try {
      List<InetAddress> addresses = resolver.resolve(host);
      return !addresses.isEmpty() && addresses.stream().allMatch(InetAddress::isLoopbackAddress);
    } catch (UnknownHostException e) {
      return false;
    }
  }

  private static boolean isIpLiteral(String host) {
    return host.contains(":") || host.matches("[0-9.]+");
  }

  /**
   * Loopback, link local, faixa privada (IPv4 e IPv6), qualquer interface, multicast, CGNAT, as
   * faixas reservadas 192.0.0.0/24, 198.18.0.0/15 e 240.0.0.0/4, e todo endereço IPv6 que embute um
   * IPv4: mapeado ({@code ::ffff:0:0/96}), IPv4-compatível ({@code ::/96}), NAT64 ({@code
   * 64:ff9b::/96}), 6to4 ({@code 2002::/16}) e Teredo ({@code 2001::/32}, servidor e cliente). O
   * IPv4 embutido passa pela mesma regra. O NAT64 de uso local ({@code 64:ff9b:1::/48}) é sempre
   * interno: o tamanho do prefixo é escolha da rede, e a tradução é para a rede local.
   */
  static boolean isInternal(InetAddress address) {
    if (address.isLoopbackAddress()
        || address.isLinkLocalAddress()
        || address.isSiteLocalAddress()
        || address.isAnyLocalAddress()
        || address.isMulticastAddress()) {
      return true;
    }
    byte[] bytes = address.getAddress();
    if (address instanceof Inet6Address) {
      return isInternalIpv6(bytes);
    }
    int first = bytes[0] & 0xff;
    int second = bytes[1] & 0xff;
    int third = bytes[2] & 0xff;
    return first == 0
        // 100.64.0.0/10, CGNAT
        || first == 100 && second >= 64 && second <= 127
        // 192.0.0.0/24, atribuições do protocolo
        || first == 192 && second == 0 && third == 0
        // 198.18.0.0/15, testes de rede
        || first == 198 && (second == 18 || second == 19)
        // 240.0.0.0/4, reservado, com o 255.255.255.255
        || first >= 240;
  }

  private static boolean isInternalIpv6(byte[] bytes) {
    // fc00::/7, endereços locais únicos; fec0::/10, site local antigo
    if ((bytes[0] & 0xfe) == 0xfc || (bytes[0] & 0xff) == 0xfe && (bytes[1] & 0xc0) == 0xc0) {
      return true;
    }
    // ::ffff:a.b.c.d (mapeado) e ::a.b.c.d (IPv4-compatível)
    if (zero(bytes, 0, 10)
        && ((bytes[10] & 0xff) == 0xff && (bytes[11] & 0xff) == 0xff
            || bytes[10] == 0 && bytes[11] == 0)) {
      return embeddedIsInternal(bytes, 12, false);
    }
    // 64:ff9b::/96, NAT64 bem conhecido
    if (startsWith(bytes, 0x00, 0x64, 0xff, 0x9b) && zero(bytes, 4, 12)) {
      return embeddedIsInternal(bytes, 12, false);
    }
    // 64:ff9b:1::/48, NAT64 de uso local
    if (startsWith(bytes, 0x00, 0x64, 0xff, 0x9b, 0x00, 0x01)) {
      return true;
    }
    // 2002::/16, 6to4: o IPv4 vem logo depois do prefixo
    if (startsWith(bytes, 0x20, 0x02)) {
      return embeddedIsInternal(bytes, 2, false);
    }
    // 2001::/32, Teredo: servidor nos bytes 4 a 7, cliente invertido nos bytes 12 a 15
    if (startsWith(bytes, 0x20, 0x01, 0x00, 0x00)) {
      return embeddedIsInternal(bytes, 4, false) || embeddedIsInternal(bytes, 12, true);
    }
    return false;
  }

  private static boolean embeddedIsInternal(byte[] bytes, int offset, boolean inverted) {
    byte[] ipv4 = new byte[4];
    for (int i = 0; i < 4; i++) {
      ipv4[i] = (byte) (inverted ? ~bytes[offset + i] : bytes[offset + i]);
    }
    try {
      return isInternal(InetAddress.getByAddress(ipv4));
    } catch (UnknownHostException e) {
      return true;
    }
  }

  private static boolean zero(byte[] bytes, int from, int to) {
    for (int i = from; i < to; i++) {
      if (bytes[i] != 0) {
        return false;
      }
    }
    return true;
  }

  private static boolean startsWith(byte[] bytes, int... prefix) {
    for (int i = 0; i < prefix.length; i++) {
      if ((bytes[i] & 0xff) != prefix[i]) {
        return false;
      }
    }
    return true;
  }

  private static Set<TrustAnchor> readAnchors(
      String prefix, List<String> locations, ResourceLoader resources) {
    if (locations.isEmpty()) {
      throw new IllegalStateException(prefix + ".trust-anchors is required");
    }
    CertificateFactory factory;
    try {
      factory = CertificateFactory.getInstance("X.509");
    } catch (CertificateException e) {
      throw new IllegalStateException("X.509 certificate factory unavailable", e);
    }
    Set<TrustAnchor> anchors = new LinkedHashSet<>();
    for (int index = 0; index < locations.size(); index++) {
      String location = locations.get(index).strip();
      boolean optional = location.startsWith(OPTIONAL_PREFIX);
      if (optional) {
        location = location.substring(OPTIONAL_PREFIX.length());
      }
      Resource resource = resources.getResource(location);
      if (!resource.exists()) {
        if (optional) {
          continue;
        }
        throw new IllegalStateException(prefix + ".trust-anchors[" + index + "] not found");
      }
      List<X509Certificate> certificates = new ArrayList<>();
      try (InputStream in = resource.getInputStream()) {
        factory.generateCertificates(in).forEach(c -> certificates.add((X509Certificate) c));
      } catch (IOException | CertificateException | ClassCastException e) {
        throw new IllegalStateException(
            prefix + ".trust-anchors[" + index + "] is not a PEM certificate");
      }
      if (certificates.isEmpty()) {
        throw new IllegalStateException(
            prefix + ".trust-anchors[" + index + "] has no certificate");
      }
      certificates.forEach(c -> anchors.add(new TrustAnchor(c, null)));
    }
    if (anchors.isEmpty()) {
      throw new IllegalStateException(prefix + ".trust-anchors: no certificate could be read");
    }
    return anchors;
  }

  /** Resolução de nomes, trocada nos testes. */
  @FunctionalInterface
  interface Resolver {
    List<InetAddress> resolve(String host) throws UnknownHostException;

    static Resolver system() {
      return host -> List.of(InetAddress.getAllByName(host));
    }
  }
}
