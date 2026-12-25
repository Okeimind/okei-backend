package io.github.okeimind.ops.internal.guard;

import io.github.okeimind.ops.internal.jobs.JobsBackgroundAutoConfiguration;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import javax.sql.DataSource;
import net.javacrumbs.shedlock.core.LockProvider;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Profile;

/**
 * Conferência dos gatilhos do banco principal, só no perfil {@code worker}, com o banco e o laço de
 * tarefas recorrentes (ShedLock). Usa o {@code DataSource} do próprio {@code worker}: o catálogo
 * não pede privilégio além do que o papel dele já tem.
 */
@AutoConfiguration(after = JobsBackgroundAutoConfiguration.class)
@Profile("worker")
@ConditionalOnBean({LockProvider.class, DataSource.class})
public class MainTriggerGuardAutoConfiguration {

  @Bean
  MainTriggerGuard mainTriggerGuard(DataSource dataSource, ObjectProvider<MeterRegistry> registry) {
    return new MainTriggerGuard(dataSource, registry.getIfAvailable(SimpleMeterRegistry::new));
  }

  @Bean
  MainTriggerGuardJob mainTriggerGuardJob(
      MainTriggerGuard guard, Clock clock, ObjectProvider<MeterRegistry> registry) {
    return new MainTriggerGuardJob(guard, clock, registry.getIfAvailable(SimpleMeterRegistry::new));
  }
}
