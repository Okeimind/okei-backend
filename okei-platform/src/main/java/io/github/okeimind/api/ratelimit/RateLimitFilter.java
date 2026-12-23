package io.github.okeimind.api.ratelimit;

import io.github.okeimind.api.error.AccessErrorResponses;
import io.github.okeimind.iam.RequestActor;
import io.github.okeimind.shared.DomainException;
import io.github.okeimind.shared.ErrorStatus;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.List;
import java.util.Objects;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import tools.jackson.databind.json.JsonMapper;

/**
 * Filtro do limite por credencial na cadeia da {@code /v1/**}, depois do {@code
 * AuthorizationFilter}: só a requisição autenticada e autorizada chega aqui, e nada do negócio
 * rodou ainda. Com ficha, escreve os cabeçalhos de limite restante e segue; sem ficha, responde 429
 * {@value #CODE} com {@code Retry-After} e os mesmos cabeçalhos, sem chamar o controller; sem
 * limite (falha do armazenamento), segue sem os cabeçalhos.
 *
 * <p>Não é bean do Spring, para o Spring Boot não o registrar também como filtro do contêiner. Age
 * só no despacho {@code REQUEST}. Não escreve em log.
 */
public final class RateLimitFilter implements Filter {

  /** Código do erro do 429. */
  public static final String CODE = "rate_limited";

  private static final String MESSAGE = "Limite de requisições excedido.";

  private final CredentialRateLimiter limiter;
  private final JsonMapper json;

  public RateLimitFilter(CredentialRateLimiter limiter, JsonMapper json) {
    this.limiter = Objects.requireNonNull(limiter, "limiter");
    this.json = Objects.requireNonNull(json, "json");
  }

  @Override
  public void doFilter(
      ServletRequest servletRequest, ServletResponse servletResponse, FilterChain chain)
      throws IOException, ServletException {
    if (!(servletRequest instanceof HttpServletRequest request)
        || !(servletResponse instanceof HttpServletResponse response)
        || request.getDispatcherType() != DispatcherType.REQUEST) {
      chain.doFilter(servletRequest, servletResponse);
      return;
    }
    Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
    if (authentication == null || !(authentication.getPrincipal() instanceof RequestActor actor)) {
      chain.doFilter(request, response);
      return;
    }
    switch (limiter.consume(actor)) {
      case RateLimitDecision.Allowed allowed -> {
        RateLimitHeaders.write(response, allowed.quota());
        chain.doFilter(request, response);
      }
      case RateLimitDecision.Limited limited -> {
        RateLimitHeaders.write(response, limited.quota());
        DomainException refused =
            new DomainException(
                ErrorStatus.TOO_MANY_REQUESTS, CODE, MESSAGE, List.of(), limited.retryAfter());
        AccessErrorResponses.write(AccessErrorResponses.domain(request, refused), response, json);
      }
      case RateLimitDecision.Unlimited unlimited -> chain.doFilter(request, response);
    }
  }
}
