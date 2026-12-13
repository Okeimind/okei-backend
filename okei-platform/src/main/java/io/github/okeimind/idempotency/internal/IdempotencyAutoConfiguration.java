package io.github.okeimind.idempotency.internal;

import io.github.okeimind.idempotency.Idempotent;
import io.github.okeimind.idempotency.ReplayReader;
import io.github.okeimind.shared.UuidV7Generator;
import io.github.okeimind.tenancy.TenantContext;
import java.time.Clock;
import javax.sql.DataSource;
import org.springframework.aop.Advisor;
import org.springframework.aop.support.DefaultPointcutAdvisor;
import org.springframework.aop.support.annotation.AnnotationMatchingPointcut;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnSingleCandidate;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Role;
import org.springframework.core.Ordered;

/**
 * Idempotência dos métodos {@link Idempotent}: o interceptor, a captura do corpo e, quando a
 * aplicação tem banco e {@link TenantContext}, a execução na transação do negócio.
 *
 * <p>O interceptor é um {@link Advisor} de infraestrutura, com a menor precedência: entra no mesmo
 * proxy da segurança de método e roda depois do {@code @PreAuthorize}, colado ao método. Sem banco,
 * um método {@link Idempotent} chamado com a chave falha fechado.
 */
@AutoConfiguration(
    after = DataSourceAutoConfiguration.class,
    afterName = "io.github.okeimind.tenancy.internal.TenancyAutoConfiguration")
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
public class IdempotencyAutoConfiguration {

  @Bean
  @Role(BeanDefinition.ROLE_INFRASTRUCTURE)
  static Advisor idempotencyAdvisor(ObjectProvider<IdempotentExecution> execution) {
    DefaultPointcutAdvisor advisor =
        new DefaultPointcutAdvisor(
            AnnotationMatchingPointcut.forMethodAnnotation(Idempotent.class),
            new IdempotencyInterceptor(execution));
    advisor.setOrder(Ordered.LOWEST_PRECEDENCE);
    return advisor;
  }

  @Bean
  RequestBodyCapture idempotencyRequestBodyCapture() {
    return new RequestBodyCapture();
  }

  @Bean
  @ConditionalOnMissingBean
  LockKeyDerivation idempotencyLockKeyDerivation() {
    return new Sha256LockKeyDerivation();
  }

  @Bean
  @ConditionalOnSingleCandidate(DataSource.class)
  IdempotencyRecordRepository idempotencyRecordRepository(DataSource dataSource) {
    return new IdempotencyRecordRepository(dataSource);
  }

  @Bean
  @ConditionalOnBean({IdempotencyRecordRepository.class, TenantContext.class})
  IdempotentExecution idempotentExecution(
      TenantContext tenants,
      IdempotencyRecordRepository records,
      LockKeyDerivation lockKeys,
      ObjectProvider<ReplayReader> readers,
      UuidV7Generator ids,
      Clock clock) {
    return new IdempotentExecution(
        tenants, records, lockKeys, readers.orderedStream().toList(), ids, clock);
  }
}
