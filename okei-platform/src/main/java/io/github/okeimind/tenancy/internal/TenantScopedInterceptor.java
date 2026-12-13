package io.github.okeimind.tenancy.internal;

import io.github.okeimind.tenancy.TenantContextException;
import io.github.okeimind.tenancy.TenantContextException.Reason;
import io.github.okeimind.tenancy.TenantScope;
import io.github.okeimind.tenancy.TenantScoped;
import java.lang.reflect.Method;
import org.aopalliance.intercept.MethodInterceptor;
import org.aopalliance.intercept.MethodInvocation;
import org.jspecify.annotations.Nullable;
import org.springframework.aop.ClassFilter;
import org.springframework.aop.MethodMatcher;
import org.springframework.aop.Pointcut;
import org.springframework.aop.support.AopUtils;
import org.springframework.aop.support.StaticMethodMatcher;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Barreira da aplicação: antes de cada chamada a repositório {@link TenantScoped}, exige escopo
 * declarado, transação ativa e o mesmo escopo aberto na transação física corrente. Sem isso, a
 * chamada falha antes de qualquer SQL.
 */
final class TenantScopedInterceptor implements MethodInterceptor {

  /** Métodos dos repositórios de tenant, salvo os de {@link Object} e os de bootstrap. */
  static final Pointcut POINTCUT =
      new Pointcut() {
        @Override
        public ClassFilter getClassFilter() {
          return TenantScoped.class::isAssignableFrom;
        }

        @Override
        public MethodMatcher getMethodMatcher() {
          return new StaticMethodMatcher() {
            @Override
            public boolean matches(Method method, Class<?> targetClass) {
              if (method.getDeclaringClass() == Object.class) {
                return false;
              }
              Method specific = AopUtils.getMostSpecificMethod(method, targetClass);
              return !AnnotatedElementUtils.hasAnnotation(specific, TenantScoped.Bootstrap.class)
                  && !AnnotatedElementUtils.hasAnnotation(method, TenantScoped.Bootstrap.class);
            }
          };
        }
      };

  @Override
  public @Nullable Object invoke(MethodInvocation invocation) throws Throwable {
    check();
    return invocation.proceed();
  }

  /** Confere as três condições e devolve o escopo da chamada. */
  static TenantScope check() {
    TenantScope declared =
        DeclaredScope.current().orElseThrow(() -> new TenantContextException(Reason.NO_SCOPE));
    if (!TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new TenantContextException(Reason.NO_TRANSACTION);
    }
    TenantScope opened =
        OpenedContexts.current().orElseThrow(() -> new TenantContextException(Reason.NOT_OPENED));
    if (!opened.equals(declared)) {
      throw new TenantContextException(Reason.SCOPE_CHANGED);
    }
    return declared;
  }
}
