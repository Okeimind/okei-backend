package io.github.okeimind.shared.outbound;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.List;
import java.util.function.Predicate;

/**
 * Decide para quais endereços uma conexão pode ir. Quem confere é quem conecta: o cliente chama
 * {@link #approve} a cada conexão nova e usa exatamente a lista devolvida, sem outra consulta.
 *
 * <p>Uma resposta de DNS com um endereço recusado recusa a tentativa inteira, mesmo com endereços
 * públicos juntos: destino honesto não devolve endereço interno, e usar só os aprovados deixaria o
 * atacante escolher quando trocar.
 *
 * <p>Resposta com mais de {@value #MAX_ADDRESSES} endereços também recusa a tentativa. O cliente
 * tenta um endereço depois do outro, e o dono do nome usaria uma lista longa para a plataforma
 * abrir centenas de conexões contra terceiros numa entrega só.
 */
final class OutboundGuard {

  /** Cobre o destino honesto com oito endereços em cada família. */
  static final int MAX_ADDRESSES = 16;

  private final OutboundRules rules;
  private final HostLookup lookup;
  private final HostRule hosts;
  private final Predicate<InetAddress> policy;

  OutboundGuard(
      OutboundRules rules, HostLookup lookup, HostRule hosts, Predicate<InetAddress> policy) {
    this.rules = rules;
    this.lookup = lookup;
    this.hosts = hosts;
    this.policy = policy;
  }

  /**
   * Endereços do nome, todos aprovados.
   *
   * @param plaintext se a conexão é por {@code http}, que só vale no loopback
   * @throws BlockedPortException porta fora da lista, salvo no loopback liberado
   * @throws BlockedAddressException nome não permitido, resposta com algum endereço recusado ou com
   *     endereços demais
   * @throws UnknownHostException nome que não resolve
   */
  List<InetAddress> approve(String host, int port, boolean plaintext) throws UnknownHostException {
    boolean listed = rules.ports().contains(port);
    if (!listed && !rules.loopback()) {
      throw new BlockedPortException();
    }
    if (!hosts.permits(host)) {
      throw new BlockedAddressException();
    }
    List<InetAddress> addresses;
    try {
      addresses = List.copyOf(lookup.resolve(host));
    } catch (UnknownHostException e) {
      // A mensagem original traz o nome.
      throw new UnknownHostException("name not resolved");
    }
    if (addresses.isEmpty()) {
      throw new UnknownHostException("name not resolved");
    }
    if (addresses.size() > MAX_ADDRESSES || !addresses.stream().allMatch(policy)) {
      throw new BlockedAddressException();
    }
    if ((plaintext || !listed) && !addresses.stream().allMatch(AddressPolicy::isLoopback)) {
      if (plaintext) {
        throw new BlockedAddressException();
      }
      throw new BlockedPortException();
    }
    return addresses;
  }
}
