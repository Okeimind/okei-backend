package io.github.okeimind.api.ratelimit;

import io.github.okeimind.shared.PublicRouteClass;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Configuração do endereço do cliente, dos limites por endereço das rotas públicas e dos limites
 * das falhas de autenticação, em {@code okei.ratelimit}. O {@link #toString()} não mostra as
 * faixas.
 *
 * @param trustedProxies faixas, em CIDR, dos proxies cujo {@code X-Forwarded-For} vale; vazia, vale
 *     sempre o endereço da conexão
 * @param ipv6Prefix bits do IPv6 que identificam o balde, de 1 a 128
 * @param publicRoutes limite de cada classe de rota pública; a classe sem valor usa o padrão dela
 * @param authFailures limites das falhas de autenticação da {@code /v1}
 */
@ConfigurationProperties("okei.ratelimit")
record AddressRateLimitProperties(
    @DefaultValue List<String> trustedProxies,
    @DefaultValue("64") int ipv6Prefix,
    @DefaultValue Map<PublicRouteClass, RouteLimit> publicRoutes,
    @DefaultValue AuthFailures authFailures) {

  AddressRateLimitProperties {
    trustedProxies = List.copyOf(trustedProxies);
    publicRoutes = Map.copyOf(publicRoutes);
    if (ipv6Prefix < 1 || ipv6Prefix > 128) {
      throw new IllegalArgumentException("okei.ratelimit.ipv6-prefix must be from 1 to 128");
    }
  }

  /**
   * Limite de uma classe de rota pública.
   *
   * @param perMinute requisições por minuto de um endereço, e o tamanho do balde; nulo usa o padrão
   *     da classe
   * @param localMaxKeys teto de chaves do mapa de baldes locais da classe
   * @param maxNewBucketsPerMinute linhas novas da classe que a instância cria por minuto; acima
   *     disso, o endereço novo não cria linha
   */
  record RouteLimit(
      @Nullable Long perMinute,
      @DefaultValue("100000") int localMaxKeys,
      @DefaultValue("1000") int maxNewBucketsPerMinute) {

    RouteLimit {
      atLeastOneNewBucket(maxNewBucketsPerMinute, "public-routes.<class>");
    }
  }

  /**
   * Limites das falhas de autenticação.
   *
   * @param perIp balde de cada endereço
   * @param perKeyId balde de cada {@code key_id} apresentado
   */
  record AuthFailures(@DefaultValue IpFailures perIp, @DefaultValue KeyIdFailures perKeyId) {}

  /**
   * Falhas de um endereço.
   *
   * @param perMinute falhas por minuto antes do 429, e o tamanho do balde
   * @param localMaxKeys teto de chaves do mapa de baldes locais da classe
   * @param maxNewBucketsPerMinute linhas novas da classe que a instância cria por minuto; acima
   *     disso, o endereço novo gasta do balde de transbordo
   */
  record IpFailures(
      @DefaultValue("30") long perMinute,
      @DefaultValue("100000") int localMaxKeys,
      @DefaultValue("1000") int maxNewBucketsPerMinute) {

    IpFailures {
      atLeastOneNewBucket(maxNewBucketsPerMinute, "auth-failures.per-ip");
    }
  }

  /**
   * Falhas de um {@code key_id} apresentado.
   *
   * @param perMinute falhas por minuto antes do 429, e o tamanho do balde
   * @param localMaxKeys teto de chaves do mapa de baldes locais da classe
   * @param maxBuckets teto de baldes da classe na tabela; acima dele, o {@code key_id} novo gasta
   *     do balde de transbordo
   * @param maxNewBucketsPerMinute linhas novas da classe que a instância cria por minuto; acima
   *     disso, o {@code key_id} novo gasta do mesmo balde de transbordo
   */
  record KeyIdFailures(
      @DefaultValue("30") long perMinute,
      @DefaultValue("100000") int localMaxKeys,
      @DefaultValue("100000") int maxBuckets,
      @DefaultValue("1000") int maxNewBucketsPerMinute) {

    KeyIdFailures {
      atLeastOneNewBucket(maxNewBucketsPerMinute, "auth-failures.per-key-id");
    }
  }

  /** Teto padrão do mapa de baldes locais de uma classe, o mesmo do {@link RouteLimit}. */
  static final int DEFAULT_LOCAL_MAX_KEYS = 100_000;

  /** Teto padrão de linhas novas por minuto de uma classe, o mesmo do {@link RouteLimit}. */
  static final int DEFAULT_MAX_NEW_BUCKETS_PER_MINUTE = 1_000;

  ClientIpResolver clientIpResolver(MeterRegistry registry) {
    return new ClientIpResolver(
        trustedProxies.stream().map(IpRange::parse).toList(), ipv6Prefix, registry);
  }

  PerMinutePolicy policyOf(PublicRouteClass routeClass) {
    RouteLimit declared = publicRoutes.get(routeClass);
    Long perMinute = declared == null ? null : declared.perMinute();
    return new PerMinutePolicy(perMinute == null ? defaultPerMinute(routeClass) : perMinute);
  }

  int localMaxKeysOf(PublicRouteClass routeClass) {
    RouteLimit declared = publicRoutes.get(routeClass);
    return declared == null ? DEFAULT_LOCAL_MAX_KEYS : declared.localMaxKeys();
  }

  int maxNewBucketsPerMinuteOf(PublicRouteClass routeClass) {
    RouteLimit declared = publicRoutes.get(routeClass);
    return declared == null
        ? DEFAULT_MAX_NEW_BUCKETS_PER_MINUTE
        : declared.maxNewBucketsPerMinute();
  }

  private static void atLeastOneNewBucket(int value, String group) {
    if (value < 1) {
      throw new IllegalArgumentException(
          "okei.ratelimit." + group + ".max-new-buckets-per-minute must be at least 1");
    }
  }

  @Override
  public String toString() {
    return "AddressRateLimitProperties[redacted]";
  }

  private static long defaultPerMinute(PublicRouteClass routeClass) {
    return switch (routeClass) {
      case TOKEN_AND_OTP, SIGN -> 30;
      case VALIDATE_BY_CODE -> 20;
      case VALIDATE_BY_FILE -> 5;
    };
  }
}
