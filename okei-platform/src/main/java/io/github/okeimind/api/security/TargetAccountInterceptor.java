package io.github.okeimind.api.security;

import io.github.okeimind.iam.RequestActor;
import io.github.okeimind.shared.DomainException;
import io.github.okeimind.shared.ErrorCodes;
import io.github.okeimind.shared.ErrorStatus;
import io.github.okeimind.shared.FieldViolation;
import io.github.okeimind.tenancy.TenantScope;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.List;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * Ponto único da regra da conta-alvo nas operações de negócio: método marcado com {@link
 * RequiresTargetAccount} chamado pela credencial de organização sem {@code account_id}, que roda no
 * escopo {@code org}, recebe 422 {@code validation_failed} nomeando {@code account_id} com o motivo
 * {@code required}. Roda depois da autenticação e antes do método e da conferência de escopo, sem
 * acesso a dado.
 */
final class TargetAccountInterceptor implements HandlerInterceptor {

  static final String MESSAGE = "Um ou mais campos são inválidos.";

  @Override
  public boolean preHandle(
      HttpServletRequest request, HttpServletResponse response, Object handler) {
    if (handler instanceof HandlerMethod method
        && requiresTarget(method)
        && actingOnTheOrganization()) {
      throw new DomainException(
          ErrorStatus.UNPROCESSABLE_CONTENT,
          ErrorCodes.VALIDATION_FAILED,
          MESSAGE,
          List.of(new FieldViolation(TargetAccountParameter.NAME, "required")),
          null);
    }
    return true;
  }

  static boolean requiresTarget(HandlerMethod method) {
    return AnnotatedElementUtils.hasAnnotation(method.getMethod(), RequiresTargetAccount.class)
        || AnnotatedElementUtils.hasAnnotation(method.getBeanType(), RequiresTargetAccount.class);
  }

  private static boolean actingOnTheOrganization() {
    Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
    return authentication != null
        && authentication.getPrincipal() instanceof RequestActor actor
        && actor.scope().level() == TenantScope.Level.ORG;
  }
}
