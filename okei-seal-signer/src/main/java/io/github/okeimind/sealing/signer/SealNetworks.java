package io.github.okeimind.sealing.signer;

import java.math.BigInteger;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Blocos de endereço de onde o {@code seal} se conecta. O tamanho de cada um e a soma têm limite: a
 * reserva só protege o {@code seal} se quase todos os endereços ficarem de fora dela.
 */
final class SealNetworks {

  static final String PROPERTY = "okei.signer.seal-networks";

  private static final String IPV4 = "[0-9]{1,3}(?:\\.[0-9]{1,3}){3}";
  private static final Pattern BLOCK =
      Pattern.compile("(" + IPV4 + "|[0-9a-fA-F]*:[0-9a-fA-F:]+(?:" + IPV4 + ")?)/([0-9]{1,3})");

  private static final int MIN_IPV4_PREFIX = 16;
  private static final int MIN_IPV6_PREFIX = 48;

  /** Quantos blocos do maior tamanho cabem na soma de cada família. */
  private static final int LARGEST_BLOCKS = 4;

  /** Bits antes do IPv4 num endereço mapeado em IPv6. */
  private static final int MAPPED_BITS = 96;

  private final List<Block> blocks;

  private SealNetworks(List<Block> blocks) {
    this.blocks = blocks;
  }

  /**
   * Lê os blocos, separados por vírgula ou espaço. Sem eles só o modo local sobe, e aí nenhuma
   * origem tem reserva.
   */
  static SealNetworks from(SignerProperties properties, Deployment deployment) {
    Optional<String> value = properties.optional(PROPERTY);
    if (value.isEmpty()) {
      if (deployment != Deployment.LOCAL) {
        throw new StartupRefusedException(PROPERTY + " is required");
      }
      return none();
    }
    List<Block> blocks = new ArrayList<>();
    // Com -1, o split mantém os itens vazios, que caem como bloco malformado.
    for (String text : value.get().strip().split("\\s*,\\s*|\\s+", -1)) {
      blocks.add(Block.parse(text));
    }
    requireLimitedSum(blocks, Inet4Address.class, MIN_IPV4_PREFIX);
    requireLimitedSum(blocks, Inet6Address.class, MIN_IPV6_PREFIX);
    return new SealNetworks(List.copyOf(blocks));
  }

  /** Dois blocos são disjuntos ou um contém o outro, então basta somar os que ninguém contém. */
  private static void requireLimitedSum(
      List<Block> blocks, Class<? extends InetAddress> family, int minPrefix) {
    List<Block> distinct =
        blocks.stream().distinct().filter(block -> family.isInstance(block.network())).toList();
    BigInteger sum =
        distinct.stream()
            .filter(block -> distinct.stream().noneMatch(other -> other.isAround(block)))
            .map(Block::size)
            .reduce(BigInteger.ZERO, BigInteger::add);
    int bits = family == Inet4Address.class ? Integer.SIZE : 2 * Long.SIZE;
    BigInteger ceiling =
        BigInteger.ONE.shiftLeft(bits - minPrefix).multiply(BigInteger.valueOf(LARGEST_BLOCKS));
    if (sum.compareTo(ceiling) > 0) {
      throw new StartupRefusedException(
          PROPERTY + " must add up to at most four /16 in IPv4 and four /48 in IPv6");
    }
  }

  /** Sem nenhum bloco: nenhuma origem tem reserva. */
  static SealNetworks none() {
    return new SealNetworks(List.of());
  }

  boolean contains(InetAddress address) {
    byte[] bytes = SourceAddress.unmapped(address).getAddress();
    return blocks.stream().anyMatch(block -> block.contains(bytes));
  }

  private record Block(InetAddress network, int prefix) {

    static Block parse(String text) {
      Matcher matcher = BLOCK.matcher(text);
      if (!matcher.matches()) {
        throw invalid();
      }
      InetAddress network = literal(matcher.group(1));
      int prefix = Integer.parseInt(matcher.group(2));
      if (network instanceof Inet4Address && matcher.group(1).contains(":")) {
        // IPv4 mapeado em IPv6: o prefixo conta os 96 bits que vêm antes do IPv4.
        prefix -= MAPPED_BITS;
      }
      Block block = new Block(network, prefix);
      if (prefix > block.bits()) {
        throw invalid();
      }
      if (prefix < (network instanceof Inet4Address ? MIN_IPV4_PREFIX : MIN_IPV6_PREFIX)) {
        throw new StartupRefusedException(
            PROPERTY + " must not have a block larger than /16 in IPv4 or /48 in IPv6");
      }
      // Bits fora do prefixo indicam erro de digitação no endereço ou no tamanho.
      if (!block.hasOnlyNetworkBits()) {
        throw invalid();
      }
      return block;
    }

    private static InetAddress literal(String text) {
      try {
        return SourceAddress.unmapped(InetAddress.ofLiteral(text));
      } catch (IllegalArgumentException e) {
        throw invalid();
      }
    }

    private static StartupRefusedException invalid() {
      return new StartupRefusedException(PROPERTY + " must have only IP blocks, as address/prefix");
    }

    private int bits() {
      return network.getAddress().length * Byte.SIZE;
    }

    private BigInteger size() {
      return BigInteger.ONE.shiftLeft(bits() - prefix);
    }

    /** Se este bloco é maior que o outro e o contém. */
    private boolean isAround(Block other) {
      return prefix < other.prefix && contains(other.network.getAddress());
    }

    private boolean hasOnlyNetworkBits() {
      byte[] own = network.getAddress();
      for (int bit = prefix; bit < own.length * 8; bit++) {
        if (bit(own, bit) != 0) {
          return false;
        }
      }
      return true;
    }

    boolean contains(byte[] address) {
      byte[] own = network.getAddress();
      if (address.length != own.length) {
        return false;
      }
      for (int bit = 0; bit < prefix; bit++) {
        if (bit(address, bit) != bit(own, bit)) {
          return false;
        }
      }
      return true;
    }

    private static int bit(byte[] bytes, int index) {
      return bytes[index / 8] >> (7 - index % 8) & 1;
    }
  }
}
