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

  private final ClientIpResolver addresses;
  private final Map<PublicRouteClass, AddressLimiter> limiters;

  PublicRouteRateLimiter(
      ClientIpResolver addresses, Function<PublicRouteClass, AddressLimiter> limiterOf) {
    this.addresses = Objects.requireNonNull(addresses, "addresses");
    this.limiters = new EnumMap<>(PublicRouteClass.class);
    for (PublicRouteClass each : PublicRouteClass.values()) {
      limiters.put(each, limiterOf.apply(each));
    }
  }

  /** Consome uma ficha do balde do endereço na classe da rota e diz se a requisição segue. */
  RateLimitDecision consume(PublicRouteClass routeClass, HttpServletRequest request) {
    AddressLimiter limiter = Objects.requireNonNull(limiters.get(routeClass));
    return limiter.consume(addresses.resolve(request), limiter.deadline());
  }

  @Override
  public String toString() {
    return "PublicRouteRateLimiter[redacted]";
  }
}
