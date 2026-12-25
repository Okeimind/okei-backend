package io.github.okeimind.ops.internal.jobs;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import javax.sql.DataSource;
import net.javacrumbs.shedlock.core.LockProvider;
import net.javacrumbs.shedlock.spring.annotation.EnableSchedulerLock;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.context.LifecycleProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * Laço de execução da fila e tarefas recorrentes, só nas instâncias com {@code
 * okei.jobs.enabled=true} (perfil {@code worker}) e com a fila ligada. As tarefas recorrentes usam
 * {@code @Scheduled} com {@code @SchedulerLock}, e o ShedLock deixa uma execução por janela no
 * cluster.
 *
 * <p>O laço da fila roda no agendador próprio do {@link JobPolling}; as tarefas recorrentes ficam
 * no agendador do Spring.
 */
@AutoConfiguration(after = JobsAutoConfiguration.class)
@ConditionalOnBean(JobRunner.class)
@ConditionalOnProperty(prefix = "okei.jobs", name = "enabled", havingValue = "true")
@EnableScheduling
@EnableConfigurationProperties(LifecycleProperties.class)
@EnableSchedulerLock(defaultLockAtMostFor = "PT10M")
public class JobsBackgroundAutoConfiguration {

  @Bean
  LockProvider schedulerLockProvider(
      DataSource dataSource,
      Clock clock,
      ObjectProvider<MeterRegistry> registry,
      ConfigurableApplicationContext context) {
    return SchedulerLocks.jdbc(
        dataSource,
        clock,
        registry.getIfAvailable(SimpleMeterRegistry::new),
        new LockedTaskRetries(context));
  }

  @Bean
  JobPolling jobPolling(JobRunner runner, JobProperties properties, LifecycleProperties lifecycle) {
    return new JobPolling(
        runner,
        properties.pollInterval(),
        lifecycle.getTimeoutPerShutdownPhase(),
        properties.releaseReserve());
  }
}
