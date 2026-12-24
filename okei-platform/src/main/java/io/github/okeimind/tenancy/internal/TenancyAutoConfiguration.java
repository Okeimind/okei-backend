package io.github.okeimind.tenancy.internal;

import io.github.okeimind.tenancy.Organizations;
import io.github.okeimind.tenancy.TenantContext;
import javax.sql.DataSource;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnSingleCandidate;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Profile;
import org.springframework.context.annotation.Role;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * Liga o interceptor dos repositórios de tenant e, quando a aplicação tem banco, o {@link
 * TenantContext} sobre o {@code DataSource} e o gerenciador de transação dela.
 */
@AutoConfiguration(
    after = {
      DataSourceAutoConfiguration.class,
      DataSourceTransactionManagerAutoConfiguration.class
    })
public class TenancyAutoConfiguration {

  @Bean
  @Role(BeanDefinition.ROLE_INFRASTRUCTURE)
  static TenantScopedPostProcessor tenantScopedPostProcessor() {
    return new TenantScopedPostProcessor();
  }

  /**
   * Contexto de tenant, só com banco. A condição fica no método: uma classe de configuração
   * aninhada seria achada pela varredura de componentes da aplicação e avaliada antes do {@code
   * DataSource} existir.
   */
  @Bean
  @ConditionalOnSingleCandidate(DataSource.class)
  TenantContext tenantContext(
      DataSource dataSource, PlatformTransactionManager transactionManager) {
    return new JdbcTenantContext(dataSource, transactionManager);
  }

  /** Escrita do estado da organização, só no perfil {@code ops} da ferramenta de operação. */
  @Bean
  @Profile("ops")
  @ConditionalOnSingleCandidate(DataSource.class)
  Organizations organizations(DataSource dataSource) {
    return new JdbcOrganizations(dataSource);
  }
}
