package io.github.okeimind.ops.internal.jobs;

import io.github.okeimind.ops.JobHandler;
import io.github.okeimind.ops.JobQueue;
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
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Liga a fila quando a aplicação tem banco. Sem {@code DataSource}, como nos perfis que ainda não
 * configuram a conexão, nenhum bean da fila é criado.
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
  JobQueue jobQueue(JobStore store, JobProperties properties, ObjectProvider<Clock> clock) {
    return new JdbcJobQueue(store, clockOf(clock), properties.maxAttempts());
  }

  @Bean
  JobRunner jobRunner(
      JobStore store,
      PlatformTransactionManager transactionManager,
      ObjectProvider<JobHandler> handlers,
      JobProperties properties,
      ObjectProvider<Clock> clock) {
    Backoff backoff =
        new Backoff(
            properties.backoffBase(),
            properties.backoffMax(),
            properties.backoffJitter(),
            () -> ThreadLocalRandom.current().nextDouble());
    return new JobRunner(
        store,
        new TransactionTemplate(transactionManager),
        handlers.orderedStream().toList(),
        clockOf(clock),
        backoff,
        properties.batchSize(),
        properties.lease());
  }

  private static Clock clockOf(ObjectProvider<Clock> clock) {
    return clock.getIfAvailable(Clock::systemUTC);
  }
}
