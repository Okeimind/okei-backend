package io.github.okeimind.shared.adapters.tsa;

import io.github.okeimind.shared.TimestampEnvironment;
import io.github.okeimind.shared.outbound.LoopbackReleaseGuard;
import io.github.okeimind.shared.outbound.OutboundClients;
import io.github.okeimind.shared.outbound.OutboundException;
import io.github.okeimind.shared.outbound.OutboundRules;
import io.github.okeimind.shared.outbound.OutboundUrl;
import io.github.okeimind.shared.outbound.RefusedUrlException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.TrustAnchor;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashSet;
import java.util.List;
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
 * <p>A URL segue as regras da saída ({@link OutboundUrl}): {@code https}, com nome de domínio no
 * host e sem usuário e senha. Fora do modo local, o nome também não pode resolver para um endereço
 * recusado, e o que não resolve é recusado na subida. No modo local, com o loopback liberado,
 * {@code http} vale só no loopback e sem credencial. As mensagens de erro nunca trazem a URL nem as
 * credenciais.
 */
final class TsaEndpoint {

  private static final Pattern OID = Pattern.compile("[0-2](\\.(0|[1-9][0-9]*))+");
  private static final String OPTIONAL_PREFIX = "optional:";
  private static final String INTERNAL_ADDRESS =
      ".url must not point to a loopback, link-local or private address";

  private final TimestampEnvironment environment;
  private final OutboundUrl url;
  private final Set<TrustAnchor> trustAnchors;
  private final @Nullable String authorization;
  private final @Nullable ASN1ObjectIdentifier acceptedPolicy;

  private TsaEndpoint(
      TimestampEnvironment environment,
      OutboundUrl url,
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
   * @param outbound regras e guarda da saída em vigor
   * @throws IllegalStateException com mensagem sem valores configurados, se a configuração não vale
   */
  static @Nullable TsaEndpoint read(
      TimestampEnvironment environment,
      TsaProperties.@Nullable Endpoint properties,
      OutboundClients outbound) {
    return read(environment, properties, outbound, new DefaultResourceLoader());
  }

  static @Nullable TsaEndpoint read(
      TimestampEnvironment environment,
      TsaProperties.@Nullable Endpoint properties,
      OutboundClients outbound,
      ResourceLoader resources) {
    String prefix = "okei.tsa." + environment.value();
    if (properties == null || isEmpty(properties)) {
      return null;
    }
    if (properties.url() == null || properties.url().isBlank()) {
      throw new IllegalStateException(prefix + ".url is required");
    }
    OutboundUrl url = readUrl(prefix, properties.url(), outbound);
    boolean https = url.https();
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

  OutboundUrl url() {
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
    return url.https();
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

  /**
   * Lê a URL com as regras da saída e, fora do modo local, confere já na subida para onde o nome
   * resolve. A conexão confere de novo. A porta é a que a URL traz: ela vem de quem opera a
   * plataforma, e não abre nada para os webhooks.
   */
  private static OutboundUrl readUrl(String prefix, String value, OutboundClients outbound) {
    OutboundUrl url;
    try {
      url = outbound.readConfigured(value.strip());
    } catch (RefusedUrlException e) {
      throw new IllegalStateException(prefix + refusal(e.reason(), outbound.rules()));
    }
    if (!outbound.rules().localMode()) {
      outbound
          .onPortsOf(List.of(url))
          .check(url)
          .ifPresent(reason -> {
            throw new IllegalStateException(
                prefix
                    + (reason == OutboundException.Reason.CONNECT
                        ? ".url host could not be resolved"
                        : INTERNAL_ADDRESS));
          });
    }
    return url;
  }

  private static String refusal(RefusedUrlException.Reason reason, OutboundRules rules) {
    return switch (reason) {
      case USER_INFO -> ".url must not carry credentials; use .username and .password";
      case SCHEME ->
          rules.localMode()
              ? ".url: http is accepted only on the loopback address, with "
                  + LoopbackReleaseGuard.PROPERTY
                  + " on"
              : ".url must use https outside the local and test environments";
      case IP_LITERAL, RESERVED_NAME -> INTERNAL_ADDRESS + ", nor use an IP address as the host";
      case FRAGMENT -> ".url must not have a fragment";
      case PORT -> ".url port is not valid";
      case HOST -> ".url must have a domain name as the host";
      case TOO_LONG, ILLEGAL_CHARACTER, MALFORMED -> ".url is not a valid URL";
    };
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
}
