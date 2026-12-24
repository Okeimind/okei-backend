package io.github.okeimind.api.ratelimit;

import jakarta.servlet.http.HttpServletRequest;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * Endereço do cliente de uma requisição. É o da conexão, e nenhum cabeçalho o muda, a não ser que a
 * conexão venha de um proxy confiável ({@code okei.ratelimit.trusted-proxies}). Nesse caso é a
 * entrada mais à direita de {@code X-Forwarded-For} fora da lista de proxies: as da direita foram
 * escritas pelos proxies, e as da esquerda, por quem chamou.
 *
 * <p>O {@code X-Forwarded-For} repetido é lido em ordem como um só. Uma entrada que não seja um
 * endereço puro (vazia, com porta, com zona, {@code unknown}), em qualquer posição, ou mais de
 * {@value #MAX_ENTRIES} entradas descartam o cabeçalho inteiro, e vale o endereço da conexão. Os
 * outros cabeçalhos de endereço ({@code Forwarded}, {@code X-Real-IP} e os dos provedores) nunca
 * são lidos.
 */
final class ClientIpResolver {

  static final String FORWARDED_FOR = "X-Forwarded-For";

  /** Entradas do cabeçalho além das quais ele é descartado. */
  static final int MAX_ENTRIES = 10;

  private final List<IpRange> trustedProxies;
  private final int ipv6Prefix;

  ClientIpResolver(List<IpRange> trustedProxies, int ipv6Prefix) {
    this.trustedProxies = List.copyOf(trustedProxies);
    this.ipv6Prefix = ipv6Prefix;
  }

  ClientAddress resolve(HttpServletRequest request) {
    InetAddress connection = connection(request.getRemoteAddr());
    InetAddress client = trusted(connection) ? forwarded(request, connection) : connection;
    return ClientAddress.of(client, ipv6Prefix);
  }

  /** O cliente segundo o proxy; o endereço da conexão quando o cabeçalho não diz. */
  private InetAddress forwarded(HttpServletRequest request, InetAddress connection) {
    List<InetAddress> entries = new ArrayList<>();
    for (String header : Collections.list(request.getHeaders(FORWARDED_FOR))) {
      for (String entry : header.split(",", -1)) {
        InetAddress address = IpAddresses.parse(entry.strip());
        if (address == null || entries.size() == MAX_ENTRIES) {
          return connection;
        }
        entries.add(address);
      }
    }
    for (InetAddress entry : entries.reversed()) {
      if (!trusted(entry)) {
        return entry;
      }
    }
    return connection;
  }

  private boolean trusted(InetAddress address) {
    return trustedProxies.stream().anyMatch(range -> range.contains(address));
  }

  /**
   * O endereço da conexão, sem a zona que o contêiner acrescenta ao IPv6 de enlace local. Sem um
   * endereço legível (só fora do contêiner), todos caem no mesmo balde.
   */
  private static InetAddress connection(@Nullable String remote) {
    String text = remote == null ? "" : remote;
    int zone = text.indexOf('%');
    InetAddress address = IpAddresses.parse(zone < 0 ? text : text.substring(0, zone));
    return address == null ? InetAddress.ofLiteral("::") : address;
  }
}
