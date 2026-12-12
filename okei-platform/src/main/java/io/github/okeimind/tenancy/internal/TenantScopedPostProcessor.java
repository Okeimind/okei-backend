package io.github.okeimind.tenancy.internal;

import org.springframework.aop.framework.AbstractAdvisingBeanPostProcessor;
import org.springframework.aop.support.DefaultPointcutAdvisor;

/**
 * Aplica o {@link TenantScopedInterceptor} a todo bean que implementa {@code TenantScoped}. O proxy
 * é de classe, porque os repositórios são injetados pelo tipo concreto, e o interceptor fica à
 * frente dos outros conselhos do bean, como o de transação.
 */
public final class TenantScopedPostProcessor extends AbstractAdvisingBeanPostProcessor {

  private static final long serialVersionUID = 1L;

  public TenantScopedPostProcessor() {
    this.advisor =
        new DefaultPointcutAdvisor(TenantScopedInterceptor.POINTCUT, new TenantScopedInterceptor());
    setProxyTargetClass(true);
    setBeforeExistingAdvisors(true);
  }
}
