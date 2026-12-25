package io.github.okeimind.api.security;

import io.github.okeimind.api.error.AccessErrorResponses;
import io.github.okeimind.api.error.DatabaseUnavailable;
import io.github.okeimind.api.paging.Paging;
import io.github.okeimind.api.ratelimit.AuthFailureLimiter;
import io.github.okeimind.api.ratelimit.CredentialRateLimiter;
import io.github.okeimind.api.ratelimit.RateLimitDecision;
import io.github.okeimind.api.ratelimit.RateLimitResponses;
import io.github.okeimind.api.security.TargetAccountParameter.Invalid;
import io.github.okeimind.api.security.TargetAccountParameter.Present;
import io.github.okeimind.api.security.TargetAccountParameter.Repeated;
import io.github.okeimind.api.security.TargetAccountParameter.Target;
import io.github.okeimind.iam.ApiKeyAuthenticator;
import io.github.okeimind.iam.AuthenticationResult;
import io.github.okeimind.iam.AuthenticationResult.Authenticated;
import io.github.okeimind.iam.AuthenticationResult.Refusal;
import io.github.okeimind.iam.CredentialCheckpoint;
import io.github.okeimind.iam.CredentialIdentity;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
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
 * <p>O limite por credencial ({@link CredentialRateLimiter}) é consultado dentro da autenticação,
 * logo depois de o segredo conferir e antes das checagens de organização, de conta e de conta-alvo.
 * Toda requisição com credencial resolvida consome uma ficha, inclusive a que termina no 403 de
 * estado ou no 404 e no 422 de {@code account_id}, e os três cabeçalhos de limite restante entram
 * na resposta antes de qualquer outra coisa. Com o balde esgotado, a resposta é o 429, e a
 * conta-alvo não é consultada. O 401 não consome ficha da credencial.
 *
 * <p>Toda falha de autenticação conta nos baldes do endereço e do {@code key_id} apresentado
 * ({@link AuthFailureLimiter}), depois da comparação do segredo. Com um deles esgotado, a falha
 * responde 429 no lugar do 401. A credencial correta não consulta esses baldes.
 *
 * <p>A conta-alvo vem só do parâmetro de consulta {@code account_id} ({@link
 * TargetAccountParameter}). Parâmetro repetido responde 400 {@code bad_request}, e vazio ou fora do
 * formato, 422 {@code validation_failed}, os dois nomeando {@code account_id} e depois da
 * autenticação: a credencial é conferida sem conta-alvo, e só a aceita recebe o 400 ou o 422.
 *
 * <p>Com o banco sem atender a consulta da credencial, responde 503 com {@code Retry-After} ({@link
 * DatabaseUnavailable}), e não 401: não se sabe se a credencial vale.
 *
 * <p>Não é bean do Spring, para o Spring Boot não o registrar também como filtro do contêiner. Age
 * só no despacho {@code REQUEST}. Não escreve em log.
 */
final class ApiKeyAuthenticationFilter implements Filter {

  private final @Nullable ApiKeyAuthenticator authenticator;
  private final CredentialRateLimiter limiter;
  private final AuthFailureLimiter failures;
  private final AuthenticationEntryPoint entryPoint;
  private final AccessDeniedHandler accessDenied;
  private final SecurityContextRepository contexts;
  private final JsonMapper json;
  private final SecurityContextHolderStrategy holder =
      SecurityContextHolder.getContextHolderStrategy();

  ApiKeyAuthenticationFilter(
      @Nullable ApiKeyAuthenticator authenticator,
      CredentialRateLimiter limiter,
      AuthFailureLimiter failures,
      AuthenticationEntryPoint entryPoint,
      AccessDeniedHandler accessDenied,
      SecurityContextRepository contexts,
      JsonMapper json) {
    this.authenticator = authenticator;
    this.limiter = Objects.requireNonNull(limiter, "limiter");
    this.failures = Objects.requireNonNull(failures, "failures");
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
    Target target = TargetAccountParameter.read(request);
    String targetAccount = target instanceof Present present ? present.accountId() : null;
    Attempt attempt = new Attempt(limiter);
    AuthenticationResult result;
    try {
      result = authenticate(request, targetAccount, attempt);
    } catch (RuntimeException failure) {
      if (!DatabaseUnavailable.causes(failure)) {
        throw failure;
      }
      if (attempt.decision != null) {
        RateLimitResponses.writeHeaders(response, attempt.decision);
      }
      AccessErrorResponses.write(DatabaseUnavailable.respond(request, failure), response, json);
      return;
    }
    RateLimitDecision decided = attempt.decision;
    if (decided != null) {
      RateLimitResponses.writeHeaders(response, decided);
    }
    switch (result) {
      case Authenticated authenticated when target instanceof Repeated ->
          AccessErrorResponses.write(
              AccessErrorResponses.domain(
                  request, Paging.repeatedParameters(List.of(TargetAccountParameter.NAME))),
              response,
              json);
      case Authenticated authenticated when target instanceof Invalid invalid ->
          AccessErrorResponses.write(
              AccessErrorResponses.invalidParameter(
                  request, TargetAccountParameter.NAME, invalid.reason()),
              response,
              json);
      case Authenticated authenticated -> {
        SecurityContext context = holder.createEmptyContext();
        context.setAuthentication(new ApiKeyAuthentication(authenticated.actor()));
        holder.setContext(context);
        contexts.saveContext(context, request, response);
        chain.doFilter(request, response);
      }
      case Refusal.UNAUTHENTICATED -> {
        Optional<Duration> wait = failures.failed(request, attempt.failedKeyId);
        if (wait.isPresent()) {
          RateLimitResponses.writeRetryLater(request, response, wait.get(), json);
        } else {
          entryPoint.commence(request, response, new BadCredentialsException("invalid api key"));
        }
      }
      case Refusal.FORBIDDEN ->
          accessDenied.handle(request, response, new AccessDeniedException("access denied"));
      case Refusal.NOT_FOUND ->
          AccessErrorResponses.write(AccessErrorResponses.notFound(request), response, json);
      case Refusal.LIMITED ->
          RateLimitResponses.writeLimited(
              request, response, (RateLimitDecision.Limited) Objects.requireNonNull(decided), json);
    }
  }

  private AuthenticationResult authenticate(
      HttpServletRequest request, @Nullable String targetAccount, CredentialCheckpoint checkpoint) {
    if (authenticator == null) {
      return Refusal.UNAUTHENTICATED;
    }
    List<@Nullable String> values = Collections.list(request.getHeaders(HttpHeaders.AUTHORIZATION));
    return authenticator.authenticate(values, targetAccount, checkpoint);
  }

  /** O que a autenticação de uma requisição informou no caminho. */
  private static final class Attempt implements CredentialCheckpoint {

    private final CredentialRateLimiter limiter;
    private @Nullable RateLimitDecision decision;
    private @Nullable String failedKeyId;

    Attempt(CredentialRateLimiter limiter) {
      this.limiter = limiter;
    }

    @Override
    public boolean admit(CredentialIdentity identity) {
      RateLimitDecision decided = limiter.consume(identity);
      decision = decided;
      return !(decided instanceof RateLimitDecision.Limited);
    }

    @Override
    public void failed(@Nullable String keyId) {
      failedKeyId = keyId;
    }
  }
}
