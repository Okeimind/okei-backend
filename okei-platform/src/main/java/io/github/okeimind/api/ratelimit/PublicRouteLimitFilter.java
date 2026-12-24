package io.github.okeimind.api.ratelimit;

import io.github.okeimind.shared.PublicRouteClass;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpFilter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import tools.jackson.databind.json.JsonMapper;

/**
 * Aplica o limite por endereço à rota pública dinâmica, antes da cadeia de segurança e de o corpo
 * ser lido. Sem ficha, 429 {@code rate_limited} com {@code Retry-After}. A requisição a uma rota
 * sem classe segue sem consultar balde nenhum. Não escreve em log.
 */
final class PublicRouteLimitFilter extends HttpFilter {

  private static final long serialVersionUID = 1L;

  private final transient PublicRoutes routes;
  private final transient PublicRouteRateLimiter limiter;
  private final transient JsonMapper json;

  PublicRouteLimitFilter(PublicRoutes routes, PublicRouteRateLimiter limiter, JsonMapper json) {
    this.routes = routes;
    this.limiter = limiter;
    this.json = json;
  }

  @Override
  protected void doFilter(
      HttpServletRequest request, HttpServletResponse response, FilterChain chain)
      throws IOException, ServletException {
    PublicRouteClass routeClass = routes.classOf(request);
    if (routeClass != null
        && limiter.consume(routeClass, request) instanceof RateLimitDecision.Limited limited) {
      RateLimitResponses.writeRetryLater(request, response, limited.retryAfter(), json);
      return;
    }
    chain.doFilter(request, response);
  }
}
