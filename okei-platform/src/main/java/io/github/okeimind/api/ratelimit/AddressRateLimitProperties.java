package io.github.okeimind.api.ratelimit;

import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Configuração do endereço do cliente, em {@code okei.ratelimit}. O {@link #toString()} não mostra
 * as faixas.
 *
 * @param trustedProxies faixas, em CIDR, dos proxies cujo {@code X-Forwarded-For} vale; vazia, vale
 *     sempre o endereço da conexão
 * @param ipv6Prefix bits do IPv6 que identificam o balde, de 1 a 128
 */
@ConfigurationProperties("okei.ratelimit")
record AddressRateLimitProperties(
    @DefaultValue List<String> trustedProxies, @DefaultValue("64") int ipv6Prefix) {

  AddressRateLimitProperties {
    trustedProxies = List.copyOf(trustedProxies);
    if (ipv6Prefix < 1 || ipv6Prefix > 128) {
      throw new IllegalArgumentException("okei.ratelimit.ipv6-prefix must be from 1 to 128");
    }
  }

  ClientIpResolver clientIpResolver() {
    return new ClientIpResolver(trustedProxies.stream().map(IpRange::parse).toList(), ipv6Prefix);
  }

  @Override
  public String toString() {
    return "AddressRateLimitProperties[redacted]";
  }
}
