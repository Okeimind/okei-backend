package io.github.okeimind.api.security;

import io.github.okeimind.api.error.AccessErrorResponses;
import io.github.okeimind.iam.ApiKeyAuthenticator;
import io.github.okeimind.iam.AuthenticationResult;
import io.github.okeimind.iam.AuthenticationResult.Authenticated;
import io.github.okeimind.iam.AuthenticationResult.Refusal;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpHeaders;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.context.SecurityContextHolderStrategy;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.access.AccessDeniedHandler;
import org.springframework.security.web.context.SecurityContextRepository;
import tools.jackson.databind.json.JsonMapper;

/**
 * Filtro de chave de API da cadeia {@code /v1/**}, antes do {@code AuthorizationFilter}.
 *
 * <p>Passa todos os valores do cabeçalho {@code Authorization} e a conta-alvo ao {@link
 * ApiKeyAuthenticator} e age conforme o resultado: grava a autenticação no contexto e segue a
 * cadeia; chama o ponto de entrada (401); chama direto o tratador de acesso negado (403), porque
 * uma {@code AccessDeniedException} lançada antes de gravar a autenticação seria levada pela
 * tradução de exceção ao ponto de entrada; ou escreve o 404. Não lê chave de query string nem de
 * corpo.
 *
 * <p>Não é bean do Spring, para o Spring Boot não o registrar também como filtro do contêiner. Age
 * só no despacho {@code REQUEST}. Não escreve em log.
 */
final class ApiKeyAuthenticationFilter implements Filter {

  private final @Nullable ApiKeyAuthenticator authenticator;
  private final TargetAccountSource targets;
  private final AuthenticationEntryPoint entryPoint;
  private final AccessDeniedHandler accessDenied;
  private final SecurityContextRepository contexts;
  private final JsonMapper json;
  private final SecurityContextHolderStrategy holder =
      SecurityContextHolder.getContextHolderStrategy();

  ApiKeyAuthenticationFilter(
      @Nullable ApiKeyAuthenticator authenticator,
      TargetAccountSource targets,
      AuthenticationEntryPoint entryPoint,
      AccessDeniedHandler accessDenied,
      SecurityContextRepository contexts,
      JsonMapper json) {
    this.authenticator = authenticator;
    this.targets = Objects.requireNonNull(targets, "targets");
    this.entryPoint = Objects.requireNonNull(entryPoint, "entryPoint");
    this.accessDenied = Objects.requireNonNull(accessDenied, "accessDenied");
    this.contexts = Objects.requireNonNull(contexts, "contexts");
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
    switch (authenticate(request)) {
      case Authenticated authenticated -> {
        SecurityContext context = holder.createEmptyContext();
        context.setAuthentication(new ApiKeyAuthentication(authenticated.actor()));
        holder.setContext(context);
        contexts.saveContext(context, request, response);
        chain.doFilter(request, response);
      }
      case Refusal.UNAUTHENTICATED ->
          entryPoint.commence(request, response, new BadCredentialsException("invalid api key"));
      case Refusal.FORBIDDEN ->
          accessDenied.handle(request, response, new AccessDeniedException("access denied"));
      case Refusal.NOT_FOUND ->
          AccessErrorResponses.write(AccessErrorResponses.notFound(request), response, json);
    }
  }

  private AuthenticationResult authenticate(HttpServletRequest request) {
    if (authenticator == null) {
      return Refusal.UNAUTHENTICATED;
    }
    List<@Nullable String> values = Collections.list(request.getHeaders(HttpHeaders.AUTHORIZATION));
    return authenticator.authenticate(values, targets.targetAccount(request));
  }
}
