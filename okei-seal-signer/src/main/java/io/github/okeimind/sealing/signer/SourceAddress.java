package io.github.okeimind.sealing.signer;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Arrays;

/** Como o endereço de origem de uma conexão é comparado e contado. */
final class SourceAddress {

  /** Bytes antes do IPv4 num endereço IPv4 mapeado em IPv6 ({@code ::ffff:a.b.c.d}). */
  private static final int MAPPED_PREFIX_BYTES = 12;

  private SourceAddress() {}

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
