package io.github.okeimind.sealing.signer;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Blocos de endereço de onde o {@code seal} se conecta. */
final class SealNetworks {

  static final String PROPERTY = "okei.signer.seal-networks";

  private static final Pattern BLOCK =
      Pattern.compile("([0-9]{1,3}(?:\\.[0-9]{1,3}){3}|[0-9a-fA-F:]{2,39})/([0-9]{1,3})");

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
      return new SealNetworks(List.of());
    }
    List<Block> blocks = new ArrayList<>();
    for (String text : value.get().strip().split("\\s*,\\s*|\\s+")) {
      blocks.add(Block.parse(text));
    }
    return new SealNetworks(List.copyOf(blocks));
  }

  boolean contains(InetAddress address) {
    byte[] bytes = address.getAddress();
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
      if (prefix == 0) {
        throw new StartupRefusedException(PROPERTY + " must not have a block with every address");
      }
      Block block = new Block(network, prefix);
      // Bits fora do prefixo indicam erro de digitação no endereço ou no tamanho.
      if (prefix > network.getAddress().length * 8 || !block.hasOnlyNetworkBits()) {
        throw invalid();
      }
      return block;
    }

    private static InetAddress literal(String text) {
      try {
        InetAddress address = InetAddress.ofLiteral(text);
        // Um IPv4 escrito como IPv6 mudaria o sentido do prefixo.
        if (address instanceof Inet4Address && text.contains(":")) {
          throw invalid();
        }
        return address;
      } catch (IllegalArgumentException e) {
        throw invalid();
      }
    }

    private static StartupRefusedException invalid() {
      return new StartupRefusedException(PROPERTY + " must have only IP blocks, as address/prefix");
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
