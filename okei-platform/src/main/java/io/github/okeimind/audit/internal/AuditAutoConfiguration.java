package io.github.okeimind.audit.internal;

import io.github.okeimind.audit.AuditTrail;
import io.github.okeimind.tenancy.TenantContext;
import java.time.Clock;
import javax.sql.DataSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnSingleCandidate;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.context.annotation.Bean;

/**
 * Trilha encadeada, só quando a aplicação tem banco e {@link TenantContext}. O {@link ChainWriter}
 * recebe o proxy de transação com {@code MANDATORY}.
 */
@AutoConfiguration(
    after = DataSourceAutoConfiguration.class,
    afterName = "io.github.okeimind.tenancy.internal.TenancyAutoConfiguration")
public class AuditAutoConfiguration {

  @Bean
  @ConditionalOnSingleCandidate(DataSource.class)
  AuditChainRepository auditChainRepository(DataSource dataSource) {
    return new AuditChainRepository(dataSource);
  }

  @Bean
  @ConditionalOnBean({AuditChainRepository.class, TenantContext.class})
  ChainWriter auditChainWriter(AuditChainRepository chains, TenantContext tenants, Clock clock) {
    return new ChainWriter(chains, tenants, clock);
  }

  @Bean
  @ConditionalOnBean(ChainWriter.class)
  AuditTrail auditTrail(ChainWriter writer, ObjectProvider<AuditEventCatalog> catalog) {
    return new JdbcAuditTrail(writer, catalog.getIfAvailable(() -> AuditEventCatalog.STANDARD));
  }
}
