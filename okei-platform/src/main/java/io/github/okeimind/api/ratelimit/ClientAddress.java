package io.github.okeimind.api.ratelimit;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.util.HexFormat;

/**
 * Endereço do cliente para o balde: o IPv4 inteiro, ou o prefixo do IPv6, porque quem recebe um
 * bloco troca de endereço à vontade dentro dele. O {@link #toString()} não mostra o endereço.
 *
 * @param address o endereço resolvido
 * @param prefix bits do endereço que valem para o balde
 */
record ClientAddress(InetAddress address, int prefix) {

  static ClientAddress of(InetAddress address, int ipv6Prefix) {
    return new ClientAddress(address, address instanceof Inet6Address ? ipv6Prefix : Integer.SIZE);
  }

  boolean isIpv4() {
    return address instanceof Inet4Address;
  }

  /** O mesmo endereço, com o balde pelos primeiros {@code bits}. */
  ClientAddress withPrefix(int bits) {
    return new ClientAddress(address, bits);
  }

  /** Os bits do balde em texto, só para a entrada do HMAC. */
  String bucketText() {
    return HexFormat.of().formatHex(IpRange.mask(address.getAddress(), prefix)) + "/" + prefix;
  }

  @Override
  public String toString() {
    return "ClientAddress[redacted]";
  }
}
