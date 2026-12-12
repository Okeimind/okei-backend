package io.github.okeimind.shared.adapters.tsa;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.util.List;
import java.util.function.Predicate;
import org.apache.hc.client5.http.DnsResolver;

/**
 * Resolução de nomes do cliente da TSA, feita a cada conexão. Devolve só os endereços aprovados, e
 * a conexão usa exatamente esses endereços: não existe uma segunda resolução entre a conferência e
 * a conexão, e um DNS que alterna entre um IP público e um interno não leva a conexão ao interno. A
 * verificação TLS continua contra o nome do host da URL.
 *
 * <p>Fora do modo local (perfil {@code local} ou {@code test} e {@code okei.environment} {@code
 * local} ou {@code test}, juntos), aprovado é o endereço que não é loopback, link local, faixa
 * privada, endereço de qualquer interface, multicast nem CGNAT ({@link TsaEndpoint#isInternal}).
 * Sem endereço aprovado, a resolução falha com {@link BlockedAddressException}.
 */
final class GuardedDnsResolver implements DnsResolver {

  private final TsaEndpoint.Resolver resolver;
  private final Predicate<InetAddress> approved;

  GuardedDnsResolver(TsaEndpoint.Resolver resolver, Predicate<InetAddress> approved) {
    this.resolver = resolver;
    this.approved = approved;
  }

  /** Política padrão: tudo no modo local, só endereço público fora dele. */
  static Predicate<InetAddress> policy(boolean localOrTest) {
    return localOrTest ? address -> true : address -> !TsaEndpoint.isInternal(address);
  }

  @Override
  public InetAddress[] resolve(String host) throws UnknownHostException {
    List<InetAddress> addresses = resolver.resolve(host).stream().filter(approved).toList();
    if (addresses.isEmpty()) {
      throw new BlockedAddressException();
    }
    return addresses.toArray(InetAddress[]::new);
  }

  @Override
  public List<InetSocketAddress> resolve(String host, int port) throws UnknownHostException {
    return List.of(resolve(host)).stream()
        .map(address -> new InetSocketAddress(address, port))
        .toList();
  }

  @Override
  public String resolveCanonicalHostname(String host) {
    // O nome da URL é o que vale para o TLS; nenhuma consulta reversa.
    return host;
  }

  /** O nome não resolveu para nenhum endereço aprovado. A mensagem não traz o nome nem o IP. */
  static final class BlockedAddressException extends UnknownHostException {
    private static final long serialVersionUID = 1L;

    BlockedAddressException() {
      super("no approved address");
    }
  }
}
