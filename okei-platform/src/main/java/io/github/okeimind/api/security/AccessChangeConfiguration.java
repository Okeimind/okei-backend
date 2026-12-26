package io.github.okeimind.api.security;

import io.github.okeimind.iam.CredentialRecheck;
import io.github.okeimind.tenancy.TenantContext;
import org.springframework.aop.Advisor;
import org.springframework.aop.support.DefaultPointcutAdvisor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.context.annotation.Role;
import org.springframework.core.Ordered;

/**
 * Liga o {@link AccessChangeInterceptor} no proxy da segurança de método, só no perfil {@code api}:
 * depois do {@code @PreAuthorize} e antes da idempotência, que tem a menor precedência, para a
 * repetição de um pedido também passar pela nova leitura.
 */
@Configuration(proxyBeanMethods = false)
@Profile("api")
public class AccessChangeConfiguration {

  @Bean
  @Role(BeanDefinition.ROLE_INFRASTRUCTURE)
  static Advisor accessChangeAdvisor(
      ObjectProvider<TenantContext> tenants, ObjectProvider<CredentialRecheck> recheck) {
    DefaultPointcutAdvisor advisor =
        new DefaultPointcutAdvisor(
            new AccessChangePointcut(), new AccessChangeInterceptor(tenants, recheck));
    advisor.setOrder(Ordered.LOWEST_PRECEDENCE - 1);
    return advisor;
  }
}
