package io.github.okeimind.ops.internal.jobs;

import io.github.okeimind.ops.JobHandler;
import io.github.okeimind.ops.JobQueue;
import io.github.okeimind.shared.UuidV7Generator;
import io.github.okeimind.tenancy.TenantContext;
import java.time.Clock;
import java.util.concurrent.ThreadLocalRandom;
import javax.sql.DataSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnSingleCandidate;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration;
import org.springframework.context.annotation.Bean;

/**
 * Liga a fila quando a aplicação tem banco. Sem {@code DataSource}, como nos perfis que ainda não
 * configuram a conexão, nenhum bean da fila é criado.
 *
 * <p>O {@link Clock} e o {@link UuidV7Generator} vêm do módulo {@code shared}; o {@link
 * TenantContext}, do módulo {@code tenancy}.
 *
 * <p>O laço de execução e as tarefas recorrentes ficam em {@link JobsBackgroundAutoConfiguration}.
 */
@AutoConfiguration(
    after = {
      DataSourceAutoConfiguration.class,
      DataSourceTransactionManagerAutoConfiguration.class
    })
@ConditionalOnSingleCandidate(DataSource.class)
@EnableConfigurationProperties(JobProperties.class)
public class JobsAutoConfiguration {

  @Bean
  JobStore jobStore(DataSource dataSource) {
    return new JobStore(dataSource);
  }

  @Bean
  JobQueue jobQueue(JobStore store, UuidV7Generator ids, Clock clock, JobProperties properties) {
    return new JdbcJobQueue(store, ids, clock, properties.maxAttempts());
  }

  @Bean
  JobRunner jobRunner(
      JobStore store,
      TenantContext tenants,
      ObjectProvider<JobHandler> handlers,
      JobProperties properties,
      Clock clock) {
    Backoff backoff =
        new Backoff(
            properties.backoffBase(),
            properties.backoffMax(),
            properties.backoffJitter(),
            () -> ThreadLocalRandom.current().nextDouble());
    return new JobRunner(
        store,
        tenants,
        handlers.orderedStream().toList(),
        clock,
        backoff,
        properties.batchSize(),
        properties.lease());
  }
}
