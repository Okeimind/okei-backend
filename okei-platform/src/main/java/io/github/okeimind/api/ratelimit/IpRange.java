package io.github.okeimind.api.ratelimit;

import java.net.InetAddress;
import java.util.Arrays;
import java.util.regex.Pattern;

/**
 * Faixa de endereços em CIDR. A mensagem da recusa não traz o texto recusado, e o {@link
 * #toString()} não mostra a faixa.
 */
final class IpRange {

  private static final Pattern PREFIX = Pattern.compile("[0-9]{1,3}");

  private final byte[] network;
  private final int prefix;

  private IpRange(byte[] network, int prefix) {
    this.network = network;
    this.prefix = prefix;
  }

  static IpRange parse(String cidr) {
    int slash = cidr.indexOf('/');
    InetAddress address = slash < 0 ? null : IpAddresses.parse(cidr.substring(0, slash));
    if (address == null || !PREFIX.matcher(cidr.substring(slash + 1)).matches()) {
      throw malformed();
    }
    int prefix = Integer.parseInt(cidr.substring(slash + 1));
    byte[] bytes = address.getAddress();
    if (prefix > bytes.length * Byte.SIZE) {
      throw malformed();
    }
    return new IpRange(mask(bytes, prefix), prefix);
  }

  boolean contains(InetAddress address) {
    byte[] bytes = address.getAddress();
    return bytes.length == network.length && Arrays.equals(mask(bytes, prefix), network);
  }

  /** Os {@code prefix} primeiros bits, com o resto em zero. */
  static byte[] mask(byte[] address, int prefix) {
    byte[] masked = address.clone();
    for (int i = 0; i < masked.length; i++) {
      int bits = Math.clamp((long) prefix - (long) i * Byte.SIZE, 0, Byte.SIZE);
      masked[i] &= (byte) (0xFF << (Byte.SIZE - bits));
    }
    return masked;
  }

  private static IllegalArgumentException malformed() {
    return new IllegalArgumentException(
        "okei.ratelimit.trusted-proxies must list ranges as address/prefix");
  }

  @Override
  public String toString() {
    return "IpRange[redacted]";
  }
}
