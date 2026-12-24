package io.github.okeimind.api.ratelimit;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.http.HttpServletRequest;
import java.net.InetAddress;
import java.util.Collections;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * Endereço do cliente de uma requisição. É o da conexão, e nenhum cabeçalho o muda, a não ser que a
 * conexão venha de um proxy confiável ({@code okei.ratelimit.trusted-proxies}). Nesse caso o {@code
 * X-Forwarded-For} é lido da direita para a esquerda: as entradas que são proxies confiáveis são
 * puladas, e a primeira fora da lista é o cliente. Nada à esquerda dela é lido nem conta, porque é
 * o próprio cliente que escreve ali. O cabeçalho repetido é lido como um só.
 *
 * <p>Quem escreveu a entrada lida foi um proxy da lista, e ela vale em IPv4 e IPv6, com porta e com
 * colchetes. Se não for legível (vazia, {@code unknown}, com zona), ou depois de {@value
 * #MAX_SKIPPED} proxies pulados, vale o endereço da conexão, e {@value #INVALID_METRIC} conta: é
 * erro de configuração do proxy, e não do cliente. Os outros cabeçalhos de endereço ({@code
 * Forwarded}, {@code X-Real-IP} e os dos provedores) nunca são lidos.
 */
final class ClientIpResolver {

  static final String FORWARDED_FOR = "X-Forwarded-For";

  /** Proxies confiáveis pulados no cabeçalho além dos quais ele é descartado. */
  static final int MAX_SKIPPED = 10;

  /** Contador, sem rótulo, das requisições em que o proxy não disse o cliente de forma legível. */
  static final String INVALID_METRIC = "okei.ratelimit.invalid_forwarded_for";

  private final List<IpRange> trustedProxies;
  private final int ipv6Prefix;
  private final Counter invalid;

  ClientIpResolver(List<IpRange> trustedProxies, int ipv6Prefix, MeterRegistry registry) {
    this.trustedProxies = List.copyOf(trustedProxies);
    this.ipv6Prefix = ipv6Prefix;
    this.invalid = registry.counter(INVALID_METRIC);
  }

  ClientAddress resolve(HttpServletRequest request) {
    InetAddress connection = connection(request.getRemoteAddr());
    InetAddress client = trusted(connection) ? forwarded(request, connection) : connection;
    return ClientAddress.of(client, ipv6Prefix);
  }

  /** O cliente segundo o proxy; o endereço da conexão quando o cabeçalho não diz. */
  private InetAddress forwarded(HttpServletRequest request, InetAddress connection) {
    int skipped = 0;
    for (String header : Collections.list(request.getHeaders(FORWARDED_FOR)).reversed()) {
      int end = header.length();
      while (end >= 0) {
        int comma = header.lastIndexOf(',', end - 1);
        InetAddress entry = IpAddresses.parseForwarded(header.substring(comma + 1, end).strip());
        if (entry != null && !trusted(entry)) {
          return entry;
        }
        if (entry == null || ++skipped > MAX_SKIPPED) {
          invalid.increment();
          return connection;
        }
        end = comma;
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
