package io.github.okeimind.api.security;

import io.github.okeimind.api.ratelimit.RateLimitResponses;
import io.github.okeimind.iam.AuthenticationResult.Refusal;
import io.github.okeimind.iam.CredentialRecheck;
import io.github.okeimind.iam.RequestActor;
import io.github.okeimind.tenancy.TenantContext;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.Optional;
import java.util.Set;
import org.aopalliance.intercept.MethodInterceptor;
import org.aopalliance.intercept.MethodInvocation;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * Ponto único da nova leitura da credencial nas gravações que mudam acesso ({@link
 * AccessChangePointcut}). Abre a transação da gravação no escopo do ator, lê a credencial de novo
 * sem o cache e só então segue para a idempotência e o método, que entram na mesma transação.
 *
 * <p>Roda depois da conferência do escopo, então a credencial sem o escopo recebe 403 sem acesso ao
 * banco. A leitura ({@code GET} e {@code HEAD}) segue sem nova consulta e sem transação aberta
 * aqui. Sem banco, a gravação falha fechada.
 *
 * <p>A credencial que não vale mais recebe o 401 de qualquer chave inválida, sem os cabeçalhos de
 * limite que a autenticação já tinha escrito.
 */
final class AccessChangeInterceptor implements MethodInterceptor {

  private static final Set<String> READS = Set.of("GET", "HEAD");

  private final ObjectProvider<TenantContext> tenants;
  private final ObjectProvider<CredentialRecheck> recheck;

  AccessChangeInterceptor(
      ObjectProvider<TenantContext> tenants, ObjectProvider<CredentialRecheck> recheck) {
    this.tenants = tenants;
    this.recheck = recheck;
  }

  @Override
  public @Nullable Object invoke(MethodInvocation invocation) throws Throwable {
    ServletRequestAttributes exchange = currentExchange();
    HttpServletRequest request = exchange.getRequest();
    if (READS.contains(request.getMethod())) {
      return invocation.proceed();
    }
    RequestActor actor = currentActor();
    try {
      return tenants
          .getObject()
          .<@Nullable Object>call(
              actor.scope(),
              transaction -> {
                refuseUnlessCurrent(actor, exchange.getResponse());
                return proceed(invocation);
              });
    } catch (ProceedFailure failure) {
      throw failure.getCause();
    }
  }

  private void refuseUnlessCurrent(RequestActor actor, @Nullable HttpServletResponse response) {
    Optional<Refusal> refusal = recheck.getObject().recheck(actor);
    if (refusal.isEmpty()) {
      return;
    }
    if (refusal.get() == Refusal.FORBIDDEN) {
      throw new AccessDeniedException("access denied");
    }
    if (response != null) {
      RateLimitResponses.clearHeaders(response);
    }
    throw new BadCredentialsException("invalid api key");
  }

  private static ServletRequestAttributes currentExchange() {
    if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes servlet) {
      return servlet;
    }
    throw new IllegalStateException("an access change runs only inside an HTTP request");
  }

  private static RequestActor currentActor() {
    Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
    if (authentication != null
        && authentication.isAuthenticated()
        && authentication.getPrincipal() instanceof RequestActor actor) {
      return actor;
    }
    throw new IllegalStateException("an access change needs an authenticated actor");
  }

  private static @Nullable Object proceed(MethodInvocation invocation) {
    try {
      return invocation.proceed();
    } catch (RuntimeException | Error e) {
      throw e;
    } catch (Throwable e) {
      throw new ProceedFailure(e);
    }
  }

  /** Exceção verificada do método, levada até fora da transação e relançada como veio. */
  private static final class ProceedFailure extends RuntimeException {

    private static final long serialVersionUID = 1L;

    ProceedFailure(Throwable cause) {
      super(null, cause, false, false);
    }

    @Override
    public synchronized Throwable getCause() {
      return super.getCause();
    }
  }
}
