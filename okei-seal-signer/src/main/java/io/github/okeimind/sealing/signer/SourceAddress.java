package io.github.okeimind.sealing.signer;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Arrays;

/** Como o endereço de origem de uma conexão é comparado e contado. */
final class SourceAddress {

  /** Bytes antes do IPv4 num endereço IPv4 mapeado em IPv6 ({@code ::ffff:a.b.c.d}). */
  private static final int MAPPED_PREFIX_BYTES = 12;

  /** Metade de um endereço IPv6: o /64, que uma máquina sozinha costuma ter inteiro. */
  private static final int IPV6_NETWORK_BYTES = 8;

  private SourceAddress() {}

  /** A quem o limite por origem conta a conexão: o endereço em IPv4, e o /64 em IPv6. */
  static InetAddress counted(InetAddress address) {
    InetAddress source = unmapped(address);
    if (!(source instanceof Inet6Address)) {
      return source;
    }
    byte[] bytes = source.getAddress();
    Arrays.fill(bytes, IPV6_NETWORK_BYTES, bytes.length, (byte) 0);
    return of(bytes);
  }

  /** O IPv4 de um endereço mapeado em IPv6; os outros voltam como vieram. */
  static InetAddress unmapped(InetAddress address) {
    if (!(address instanceof Inet6Address)) {
      return address;
    }
    byte[] bytes = address.getAddress();
    for (int i = 0; i < MAPPED_PREFIX_BYTES; i++) {
      if (bytes[i] != (byte) (i < MAPPED_PREFIX_BYTES - 2 ? 0 : 0xff)) {
        return address;
      }
    }
    return of(Arrays.copyOfRange(bytes, MAPPED_PREFIX_BYTES, bytes.length));
  }

  private static InetAddress of(byte[] bytes) {
    try {
      return InetAddress.getByAddress(bytes);
    } catch (UnknownHostException e) {
      throw new IllegalStateException("an address has 4 or 16 bytes", e);
    }
  }
}
