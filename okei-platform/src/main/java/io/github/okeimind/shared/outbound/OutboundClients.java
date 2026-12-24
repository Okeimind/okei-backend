package io.github.okeimind.shared.outbound;

import io.micrometer.core.instrument.MeterRegistry;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.security.NoSuchAlgorithmException;
import java.util.Collection;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import javax.net.ssl.SSLContext;

/**
 * Cria os clientes de saída, todos com a mesma política de endereços, a mesma leitura de URL e os
 * mesmos tetos de cabeçalho. Cada uso tem o próprio {@link OutboundHttp}, com executor de DNS, pool
 * de conexões, prazos e lista de portas só dele: um integrador que prende as consultas e as
 * conexões esgota a instância dos webhooks, e a TSA continua.
 *
 * <p>As portas de {@code okei.outbound.ports} são as dos webhooks. A TSA fala só com as portas das
 * URLs configuradas dela ({@link #readConfigured} e {@link #onPortsOf}).
 */
public final class OutboundClients {

  private final OutboundProperties properties;
  private final OutboundRules rules;
  private final HostLookup lookup;
  private final HostRule hosts;
  private final Predicate<InetAddress> policy;
  private final SSLContext tls;
  private final MeterRegistry registry;

  /**
   * Com a política de endereços do ambiente e a cadeia confiável do sistema.
   *
   * @throws IllegalStateException com o loopback liberado fora do modo local
   */
  public OutboundClients(
      OutboundProperties properties, boolean localMode, HostLookup lookup, MeterRegistry registry) {
    this(
        properties,
        properties.rules(localMode),
        lookup,
        HostRule.any(),
        properties.allowLoopback() ? AddressPolicy.publicOrLoopback() : AddressPolicy.publicOnly(),
        systemTls(),
        registry);
  }

  /** Só para os testes: política e TLS dados. */
  OutboundClients(
      OutboundProperties properties,
      OutboundRules rules,
      HostLookup lookup,
      HostRule hosts,
      Predicate<InetAddress> policy,
      SSLContext tls,
      MeterRegistry registry) {
    this.properties = properties;
    this.rules = rules;
    this.lookup = lookup;
    this.hosts = hosts;
    this.policy = policy;
    this.tls = tls;
    this.registry = registry;
  }

  private static SSLContext systemTls() {
    try {
      return SSLContext.getDefault();
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("Default TLS context unavailable", e);
    }
  }

  /** Os mesmos clientes, restritos aos nomes que a regra permite. */
  public OutboundClients restrictedTo(HostRule rule) {
    return new OutboundClients(properties, rules, lookup, rule, policy, tls, registry);
  }

  /**
   * Os mesmos clientes, com a lista de portas trocada pelas portas das URLs dadas. Sem URL, só a
   * 443.
   */
  public OutboundClients onPortsOf(Collection<OutboundUrl> urls) {
    Set<Integer> ports =
        urls.isEmpty()
            ? Set.of(443)
            : urls.stream().map(OutboundUrl::port).collect(Collectors.toUnmodifiableSet());
    return new OutboundClients(
        properties,
        new OutboundRules(ports, rules.maxUrlLength(), rules.localMode(), rules.loopback()),
        lookup,
        hosts,
        policy,
        tls,
        registry);
  }

  /** Regras em vigor, para a leitura da URL. */
  public OutboundRules rules() {
    return rules;
  }

  /** Lê a URL com as regras em vigor. */
  public OutboundUrl read(String url) {
    return OutboundUrl.read(url, rules);
  }

  /**
   * Lê uma URL da configuração da plataforma, em qualquer porta. Para URL de integrador, use {@link
   * #read}. Quem conecta é um cliente criado com {@link #onPortsOf}.
   */
  public OutboundUrl readConfigured(String url) {
    return OutboundUrl.readOnAnyPort(url, rules);
  }

  /**
   * Resolve o destino agora e confere os endereços, para recusar na subida uma URL de configuração
   * que aponta para dentro. Não substitui a conferência da conexão, que resolve de novo.
   *
   * @return vazio se o destino é aceito; senão {@code BLOCKED_ADDRESS}, {@code PORT} ou, para o
   *     nome que não resolve, {@code CONNECT}
   */
  public Optional<OutboundException.Reason> check(OutboundUrl url) {
    try {
      guard().approve(url.host(), url.port(), !url.https());
      return Optional.empty();
    } catch (BlockedAddressException e) {
      return Optional.of(OutboundException.Reason.BLOCKED_ADDRESS);
    } catch (BlockedPortException e) {
      return Optional.of(OutboundException.Reason.PORT);
    } catch (UnknownHostException e) {
      return Optional.of(OutboundException.Reason.CONNECT);
    }
  }

  /** Cliente das entregas de webhook, com os prazos e o teto das propriedades. */
  public OutboundHttp webhook() {
    return open(
        OutboundUse.WEBHOOK,
        new OutboundLimits(
            properties.attemptTimeout(),
            properties.connectTimeout(),
            properties.attemptTimeout(),
            (int) properties.maxResponseSize().toBytes(),
            properties.maxLookups(),
            properties.maxConnections()));
  }

  /** Cliente com prazos e teto de corpo próprios. Quem abre fecha. */
  public OutboundHttp open(OutboundUse use, OutboundLimits limits) {
    return new OutboundHttp(
        use,
        guard(),
        limits,
        (int) properties.maxHeaderSize().toBytes(),
        properties.maxHeaders(),
        tls,
        new OutboundMetrics(registry));
  }

  private OutboundGuard guard() {
    return new OutboundGuard(rules, lookup, hosts, policy);
  }
}
