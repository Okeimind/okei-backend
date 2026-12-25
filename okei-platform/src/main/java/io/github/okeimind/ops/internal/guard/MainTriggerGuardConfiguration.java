package io.github.okeimind.ops.internal.guard;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import javax.sql.DataSource;
import net.javacrumbs.shedlock.core.LockProvider;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Profile;

/**
 * Conferência dos gatilhos do banco principal, só no perfil {@code worker}, com o banco e o laço de
 * tarefas recorrentes (ShedLock). Usa o {@code DataSource} do próprio {@code worker}: o catálogo
 * não pede privilégio além do que o papel dele já tem.
 *
 * <p>Quem importa esta classe é a {@code WorkerStartupConfiguration}, da raiz da aplicação, depois
 * de todas as configurações automáticas. Ela não é uma delas, para que {@code
 * spring.autoconfigure.exclude} não a tire, e não tem {@code @Configuration}: a varredura de
 * componentes a leria antes do banco e da trava existirem, e a condição a tiraria.
 */
@Profile("worker")
@ConditionalOnBean({LockProvider.class, DataSource.class})
public class MainTriggerGuardConfiguration {

  @Bean
  static MainTriggerGuard mainTriggerGuard(
      DataSource dataSource, ObjectProvider<MeterRegistry> registry) {
    return new MainTriggerGuard(dataSource, registry.getIfAvailable(SimpleMeterRegistry::new));
  }

  @Bean
  static MainTriggerGuardJob mainTriggerGuardJob(
      MainTriggerGuard guard, Clock clock, ObjectProvider<MeterRegistry> registry) {
    return new MainTriggerGuardJob(guard, clock, registry.getIfAvailable(SimpleMeterRegistry::new));
  }
}
