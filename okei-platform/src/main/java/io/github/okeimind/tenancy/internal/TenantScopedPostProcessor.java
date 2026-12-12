package io.github.okeimind.tenancy.internal;

import org.springframework.aop.framework.AbstractAdvisingBeanPostProcessor;
import org.springframework.aop.support.DefaultPointcutAdvisor;

/**
 * Aplica o {@link TenantScopedInterceptor} a todo bean que implementa {@code TenantScoped}. O proxy
 * é de classe, porque os repositórios são injetados pelo tipo concreto.
 *
 * <p>O interceptor fica depois dos outros conselhos do bean, como o de transação. Assim, num método
 * com {@code @Transactional} próprio, ele confere a transação em que o SQL vai rodar: uma {@code
 * REQUIRES_NEW} não tem a marca do contexto, e um {@code NOT_SUPPORTED} roda sem transação, e os
 * dois falham antes do SQL.
 */
public final class TenantScopedPostProcessor extends AbstractAdvisingBeanPostProcessor {

  private static final long serialVersionUID = 1L;

  public TenantScopedPostProcessor() {
    this.advisor =
        new DefaultPointcutAdvisor(TenantScopedInterceptor.POINTCUT, new TenantScopedInterceptor());
    setProxyTargetClass(true);
    setBeforeExistingAdvisors(false);
  }
}
