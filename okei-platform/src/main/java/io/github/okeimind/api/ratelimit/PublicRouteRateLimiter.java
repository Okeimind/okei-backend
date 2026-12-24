package io.github.okeimind.api.ratelimit;

import io.github.okeimind.shared.PublicRouteClass;
import jakarta.servlet.http.HttpServletRequest;
import java.util.EnumMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;

/**
 * Limite por endereço das rotas públicas: um balde por classe e por endereço do cliente ({@link
 * ClientIpResolver}), com o valor de cada classe na configuração. O {@link #toString()} não mostra
 * nada.
 */
final class PublicRouteRateLimiter {

  private final BucketKeys keys;
  private final ClientIpResolver addresses;
  private final Map<PublicRouteClass, PerMinutePolicy> policies;
  private final Map<PublicRouteClass, ClassLimiter> limiters;

  PublicRouteRateLimiter(
      BucketKeys keys,
      ClientIpResolver addresses,
      Function<PublicRouteClass, PerMinutePolicy> policyOf,
      Function<PublicRouteClass, ClassLimiter> limiterOf) {
    this.keys = Objects.requireNonNull(keys, "keys");
    this.addresses = Objects.requireNonNull(addresses, "addresses");
    this.policies = new EnumMap<>(PublicRouteClass.class);
    this.limiters = new EnumMap<>(PublicRouteClass.class);
    for (PublicRouteClass each : PublicRouteClass.values()) {
      policies.put(each, policyOf.apply(each));
      limiters.put(each, limiterOf.apply(each));
    }
  }

  /** Consome uma ficha do balde do endereço na classe da rota e diz se a requisição segue. */
  RateLimitDecision consume(PublicRouteClass routeClass, HttpServletRequest request) {
    ClassLimiter limiter = Objects.requireNonNull(limiters.get(routeClass));
    PerMinutePolicy policy = Objects.requireNonNull(policies.get(routeClass));
    long deadline = limiter.deadline();
    byte[] key = keys.address(BucketClass.of(routeClass), addresses.resolve(request), policy);
    return limiter.consume(key, policy, deadline);
  }

  @Override
  public String toString() {
    return "PublicRouteRateLimiter[redacted]";
  }
}
