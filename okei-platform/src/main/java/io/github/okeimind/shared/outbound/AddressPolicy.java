package io.github.okeimind.shared.outbound;

import java.net.InetAddress;
import java.util.List;
import java.util.function.Predicate;

/**
 * Política única dos endereços para os quais a plataforma abre conexão. As listas são fixas, a
 * partir do registro de endereços de uso especial.
 *
 * <p>Em IPv4, é aprovado o que não está em nenhuma faixa recusada. Em IPv6 vale o contrário: só é
 * aprovado o unicast global ({@code 2000::/3}), menos as exceções de dentro dele. O loopback, os
 * endereços locais, o multicast e os que embutem um IPv4 (mapeado, compatível, SIIT e NAT64) ficam
 * de fora sem precisar de lista, com qualquer IPv4 dentro, assim como as faixas que ainda vierem a
 * ser reservadas. NAT64 com prefixo próprio da rede não se reconhece pelo endereço e fica com a
 * política de egress.
 */
public final class AddressPolicy implements Predicate<InetAddress> {

  private static final List<Range> REFUSED_IPV4 =
      List.of(
          // "esta rede" e o endereço de qualquer interface
          ipv4(8, 0, 0, 0, 0),
          // redes privadas
          ipv4(8, 10, 0, 0, 0),
          ipv4(12, 172, 16, 0, 0),
          ipv4(16, 192, 168, 0, 0),
          // CGNAT, com o serviço de metadados em 100.100.100.200
          ipv4(10, 100, 64, 0, 0),
          // loopback
          ipv4(8, 127, 0, 0, 0),
          // link local, com o serviço de metadados em 169.254.169.254
          ipv4(16, 169, 254, 0, 0),
          // atribuições de protocolo, com o serviço de metadados em 192.0.0.192
          ipv4(24, 192, 0, 0, 0),
          // documentação
          ipv4(24, 192, 0, 2, 0),
          ipv4(24, 198, 51, 100, 0),
          ipv4(24, 203, 0, 113, 0),
          // relé 6to4 obsoleto
          ipv4(24, 192, 88, 99, 0),
          // testes de desempenho de rede
          ipv4(15, 198, 18, 0, 0),
          // multicast
          ipv4(4, 224, 0, 0, 0),
          // reservado, com o 255.255.255.255
          ipv4(4, 240, 0, 0, 0),
          // serviço da plataforma de nuvem numa faixa pública
          ipv4(32, 168, 63, 129, 16));

  /** Unicast global, o único espaço de IPv6 em que há destino público. */
  private static final Range GLOBAL_IPV6 = ipv6(3, 0x2000);

  /** Exceções de dentro do unicast global. */
  private static final List<Range> REFUSED_GLOBAL_IPV6 =
      List.of(
          // atribuições de protocolo, com o Teredo em 2001::/32
          ipv6(23, 0x2001, 0x0000),
          // documentação
          ipv6(32, 0x2001, 0x0db8),
          ipv6(20, 0x3fff, 0x0000),
          // 6to4, com qualquer IPv4 embutido
          ipv6(16, 0x2002));

  private static final AddressPolicy PUBLIC = new AddressPolicy(false);
  private static final AddressPolicy PUBLIC_OR_LOOPBACK = new AddressPolicy(true);

  private final boolean loopback;

  private AddressPolicy(boolean loopback) {
    this.loopback = loopback;
  }

  /** Só endereço público. Vale em todo ambiente que não é o modo local. */
  public static AddressPolicy publicOnly() {
    return PUBLIC;
  }

  /**
   * Endereço público, {@code 127.0.0.0/8} e {@code ::1}. As outras faixas internas continuam
   * recusadas. Só no modo local, com a liberação do loopback ligada.
   */
  static AddressPolicy publicOrLoopback() {
    return PUBLIC_OR_LOOPBACK;
  }

  /** Se a plataforma pode abrir conexão para o endereço. */
  @Override
  public boolean test(InetAddress address) {
    return loopback && isLoopback(address) || !isRefused(address.getAddress());
  }

  /** Só {@code 127.0.0.0/8} e {@code ::1}, sem as formas que embutem o IPv4 em IPv6. */
  static boolean isLoopback(InetAddress address) {
    return address.isLoopbackAddress();
  }

  private static boolean isRefused(byte[] address) {
    if (address.length == 4) {
      return REFUSED_IPV4.stream().anyMatch(range -> range.contains(address));
    }
    return !GLOBAL_IPV6.contains(address)
        || REFUSED_GLOBAL_IPV6.stream().anyMatch(range -> range.contains(address));
  }

  private static Range ipv4(int bits, int a, int b, int c, int d) {
    return new Range(new byte[] {(byte) a, (byte) b, (byte) c, (byte) d}, bits);
  }

  /** Prefixo pelos primeiros grupos de 16 bits; os que faltam valem zero. */
  private static Range ipv6(int bits, int... groups) {
    byte[] prefix = new byte[16];
    for (int i = 0; i < groups.length; i++) {
      prefix[2 * i] = (byte) (groups[i] >> 8);
      prefix[2 * i + 1] = (byte) groups[i];
    }
    return new Range(prefix, bits);
  }

  @SuppressWarnings("ArrayRecordComponent")
  private record Range(byte[] prefix, int bits) {

    boolean contains(byte[] address) {
      int whole = bits / 8;
      for (int i = 0; i < whole; i++) {
        if (address[i] != prefix[i]) {
          return false;
        }
      }
      int rest = bits % 8;
      if (rest == 0) {
        return true;
      }
      int mask = 0xff << (8 - rest) & 0xff;
      return (address[whole] & mask) == (prefix[whole] & mask);
    }
  }
}
