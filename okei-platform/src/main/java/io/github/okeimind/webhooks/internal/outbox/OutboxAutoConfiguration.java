package io.github.okeimind.webhooks.internal.outbox;

import io.github.okeimind.shared.UuidV7Generator;
import io.github.okeimind.tenancy.TenantContext;
import io.github.okeimind.webhooks.OutboxWriter;
import java.time.Clock;
import javax.sql.DataSource;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnSingleCandidate;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.context.annotation.Bean;

/**
 * Escritor do outbox, só quando a aplicação tem banco, {@link TenantContext} e o gerador de UUIDv7.
 * O {@link OutboxRows} recebe o proxy de transação com {@code MANDATORY}.
 */
@AutoConfiguration(
    after = DataSourceAutoConfiguration.class,
    afterName = "io.github.okeimind.tenancy.internal.TenancyAutoConfiguration")
public class OutboxAutoConfiguration {

  @Bean
  @ConditionalOnSingleCandidate(DataSource.class)
  OutboxRepository outboxRepository(DataSource dataSource) {
    return new OutboxRepository(dataSource);
  }

  @Bean
  @ConditionalOnBean({OutboxRepository.class, TenantContext.class, UuidV7Generator.class})
  OutboxRows outboxRows(
      OutboxRepository repository, TenantContext tenants, UuidV7Generator ids, Clock clock) {
    return new OutboxRows(repository, tenants, ids, clock);
  }

  @Bean
  @ConditionalOnBean(OutboxRows.class)
  OutboxWriter outboxWriter(OutboxRows rows) {
    return new CheckedOutboxWriter(rows);
  }
}
