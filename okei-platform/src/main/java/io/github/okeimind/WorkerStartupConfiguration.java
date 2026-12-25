package io.github.okeimind;

import org.springframework.beans.factory.ListableBeanFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.DeferredImportSelector;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Lazy;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.core.type.AnnotationMetadata;

/**
 * No perfil {@code worker}, a conferência da subida ({@link WorkerStartupCheck}) e a dos gatilhos
 * do banco principal. A {@link OkeiApplication} importa esta classe direto. Ela não é configuração
 * automática, porque {@code spring.autoconfigure.exclude} tiraria a recusa junto com o que ela
 * confere, e tiraria também a conferência dos gatilhos.
 */
@Configuration(proxyBeanMethods = false)
@Profile("worker")
@Import(WorkerStartupConfiguration.TriggerGuard.class)
public class WorkerStartupConfiguration {

  /** Estático porque é {@code BeanFactoryPostProcessor} e roda antes dos outros beans. */
  @Bean
  @Lazy(false)
  static WorkerStartupCheck workerStartupCheck(ListableBeanFactory beans, Environment environment) {
    return new WorkerStartupCheck(beans, environment);
  }

  /**
   * A conferência dos gatilhos do banco principal, pelo nome da classe: a raiz da aplicação não
   * depende dos pacotes internos dos módulos. Ela precisa do banco e da trava das tarefas, que são
   * de configurações automáticas; sem ordem declarada, este seletor roda depois do seletor delas.
   */
  static final class TriggerGuard implements DeferredImportSelector {

    static final String CONFIGURATION =
        "io.github.okeimind.ops.internal.guard.MainTriggerGuardConfiguration";

    @Override
    public String[] selectImports(AnnotationMetadata importingClass) {
      return new String[] {CONFIGURATION};
    }
  }
}
