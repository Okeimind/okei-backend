package io.github.okeimind;

import org.springframework.beans.factory.ListableBeanFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Lazy;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;

/**
 * No perfil {@code worker}, a conferência da subida ({@link WorkerStartupCheck}). A {@link
 * OkeiApplication} importa esta classe direto. Ela não é configuração automática, porque {@code
 * spring.autoconfigure.exclude} tiraria a recusa junto com o que ela confere.
 */
@Configuration(proxyBeanMethods = false)
@Profile("worker")
public class WorkerStartupConfiguration {

  /** Estático porque é {@code BeanFactoryPostProcessor} e roda antes dos outros beans. */
  @Bean
  @Lazy(false)
  static WorkerStartupCheck workerStartupCheck(ListableBeanFactory beans, Environment environment) {
    return new WorkerStartupCheck(beans, environment);
  }
}
