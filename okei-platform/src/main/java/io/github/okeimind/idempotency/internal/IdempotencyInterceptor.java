package io.github.okeimind.idempotency.internal;

import io.github.okeimind.iam.RequestActor;
import io.github.okeimind.idempotency.IdempotencyKey;
import io.github.okeimind.idempotency.Idempotent;
import io.github.okeimind.tenancy.TenantScope;
import jakarta.servlet.http.HttpServletRequest;
import java.lang.reflect.Method;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import org.aopalliance.intercept.MethodInterceptor;
import org.aopalliance.intercept.MethodInvocation;
import org.jspecify.annotations.Nullable;
import org.springframework.aop.support.AopUtils;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.firewall.RequestRejectedException;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.servlet.HandlerMapping;

/**
 * Interceptor dos métodos {@link Idempotent}. Roda depois da autenticação, do escopo de API
 * ({@code @PreAuthorize}) e da leitura do corpo, imediatamente antes do método.
 *
 * <ul>
 *   <li>método HTTP diferente de {@code POST}: segue sem idempotência, e o cabeçalho é ignorado;
 *   <li>sem o cabeçalho: segue sem idempotência, sem registro e sem trava;
 *   <li>cabeçalho malformado ou repetido, inclusive o que o firewall do Spring Security recusa na
 *       leitura: 422 antes de qualquer acesso ao banco;
 *   <li>sem ator autenticado: falha fechado, antes do banco;
 *   <li>com a chave: o dono vem do ator, e o método roda pela {@link IdempotentExecution}.
 * </ul>
 *
 * <p>O dono nunca vem de cabeçalho, corpo ou consulta. A credencial de conta é dona das chaves dela
 * na conta; a credencial de organização é dona em nome da organização, também quando age numa
 * conta-alvo, caso em que a conta-alvo entra no pedido pela consulta.
 */
final class IdempotencyInterceptor implements MethodInterceptor {

  private final ObjectProvider<IdempotentExecution> execution;

  IdempotencyInterceptor(ObjectProvider<IdempotentExecution> execution) {
    this.execution = execution;
  }

  @Override
  public @Nullable Object invoke(MethodInvocation invocation) throws Throwable {
    Idempotent idempotent = annotation(invocation);
    if (idempotent == null) {
      return invocation.proceed();
    }
    HttpServletRequest request = currentRequest();
    String method = request.getMethod();
    if (!"POST".equals(method)) {
      return invocation.proceed();
    }
    List<String> values;
    try {
      values = Collections.list(request.getHeaders(IdempotencyKey.HEADER));
    } catch (RequestRejectedException e) {
      // O firewall recusa o valor com controle C1, como o emoji e o euro lidos em ISO-8859-1.
      throw IdempotencyKey.malformed();
    }
    if (values.isEmpty()) {
      return invocation.proceed();
    }
    IdempotencyKey key = IdempotencyKey.parse(values);
    RequestActor actor = currentActor();
    String route = route(request);
    byte[] requestSha256 =
        RequestFingerprint.sha256(
            method,
            route,
            pathVariables(request),
            request.getQueryString(),
            RequestBodyCapture.bodyOf(request));
    RecordKey recordKey =
        new RecordKey(actor.scope().environment(), owner(actor), method, route, key);
    try {
      return execution
          .getObject()
          .execute(
              actor, recordKey, requestSha256, idempotent.resource(), () -> proceed(invocation));
    } catch (ProceedFailure failure) {
      throw failure.getCause();
    }
  }

  /** Dono da chave: a credencial autenticada, nunca um valor do pedido. */
  static RecordKey.Owner owner(RequestActor actor) {
    TenantScope scope = actor.scope();
    if (actor.onBehalfOf() == null && scope.level() == TenantScope.Level.ACCOUNT) {
      return new RecordKey.Owner(RecordKey.Owner.ACCOUNT, scope.accountId());
    }
    return new RecordKey.Owner(RecordKey.Owner.ORGANIZATION, scope.organizationId());
  }

  private static @Nullable Idempotent annotation(MethodInvocation invocation) {
    Method method = invocation.getMethod();
    Object target = invocation.getThis();
    Method specific =
        target == null ? method : AopUtils.getMostSpecificMethod(method, target.getClass());
    Idempotent found = AnnotatedElementUtils.findMergedAnnotation(specific, Idempotent.class);
    return found != null
        ? found
        : AnnotatedElementUtils.findMergedAnnotation(method, Idempotent.class);
  }

  private static HttpServletRequest currentRequest() {
    RequestAttributes attributes = RequestContextHolder.getRequestAttributes();
    if (attributes instanceof ServletRequestAttributes servlet) {
      return servlet.getRequest();
    }
    throw new IllegalStateException("an idempotent method runs only inside an HTTP request");
  }

  private static RequestActor currentActor() {
    Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
    if (authentication != null
        && authentication.isAuthenticated()
        && authentication.getPrincipal() instanceof RequestActor actor) {
      return actor;
    }
    throw new IllegalStateException("an idempotent request needs an authenticated actor");
  }

  private static String route(HttpServletRequest request) {
    if (request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE)
        instanceof String pattern) {
      return pattern;
    }
    throw new IllegalStateException("the route template of the request is unknown");
  }

  @SuppressWarnings("unchecked")
  private static Map<String, String> pathVariables(HttpServletRequest request) {
    Object variables = request.getAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE);
    return variables instanceof Map<?, ?> map ? (Map<String, String>) map : Map.of();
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
