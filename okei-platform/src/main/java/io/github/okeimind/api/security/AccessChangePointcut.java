package io.github.okeimind.api.security;

import java.lang.reflect.Method;
import java.util.Set;
import org.jspecify.annotations.Nullable;
import org.springframework.aop.support.AopUtils;
import org.springframework.aop.support.StaticMethodMatcherPointcut;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.security.access.prepost.PreAuthorize;

/**
 * Os métodos de controller que exigem um escopo de administração de acesso, pelo
 * {@code @PreAuthorize} do método ou da classe. A classe sai do escopo, e não de uma lista de
 * rotas: a rota nova que exige um deles entra sozinha.
 */
final class AccessChangePointcut extends StaticMethodMatcherPointcut {

  /** Escopos cujas gravações criam, mudam ou tiram acesso ou destino de dado. */
  private static final Set<String> SCOPES =
      Set.of("credentials:manage", "accounts:manage", "webhooks:manage");

  @Override
  public boolean matches(Method method, Class<?> targetClass) {
    PreAuthorize rule = rule(AopUtils.getMostSpecificMethod(method, targetClass), targetClass);
    return rule != null
        && SCOPES.stream()
            .anyMatch(scope ->
                rule.value().contains("'" + ApiKeyAuthentication.SCOPE_PREFIX + scope + "'"));
  }

  private static @Nullable PreAuthorize rule(Method method, Class<?> targetClass) {
    PreAuthorize own = AnnotatedElementUtils.findMergedAnnotation(method, PreAuthorize.class);
    return own != null
        ? own
        : AnnotatedElementUtils.findMergedAnnotation(targetClass, PreAuthorize.class);
  }
}
