package io.github.okeimind.notifications.internal;

import io.github.okeimind.notifications.NotificationPort;
import io.github.okeimind.notifications.ProviderAdapter;
import io.github.okeimind.notifications.adapters.sink.IntegrationSink;
import io.github.okeimind.notifications.adapters.sink.LocalEmailSink;
import io.github.okeimind.notifications.adapters.sink.LocalSmsSink;
import io.github.okeimind.shared.DeploymentEnvironment;
import io.github.okeimind.shared.LocalEnvironmentGuard;
import java.util.List;
import java.util.Set;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.context.EnvironmentAware;
import org.springframework.core.env.Environment;

/**
 * Onde cada adaptador de notificação pode subir, pelo valor de {@code okei.environment}:
 *
 * <ul>
 *   <li>a propriedade {@value #SINK_ENABLED} ligada só é aceita com {@code local}, {@code test} ou
 *       {@code integration}, e o sink dela só sobe com {@code integration};
 *   <li>um adaptador de provedor real ({@link ProviderAdapter}) é recusado nesses três valores;
 *   <li>neles, toda porta que não é um dos sinks também é recusada, pela classe do objeto.
 * </ul>
 *
 * <p>Vale em todos os papéis. As duas primeiras recusas rodam antes de qualquer bean da aplicação
 * ser criado. A última roda na criação de cada porta, porque o método {@code @Bean} que devolve
 * {@link NotificationPort} esconde a classe e a anotação até lá. A mensagem de recusa nomeia a
 * propriedade ou o bean e nunca traz o valor.
 */
public final class NotificationEnvironment
    implements BeanFactoryPostProcessor, BeanPostProcessor, EnvironmentAware {

  /** Liga o sink do ambiente de integração. */
  public static final String SINK_ENABLED = "okei.notifications.integration-sink.enabled";

  /** Valores de {@code okei.environment} em que nenhuma mensagem sai para uma pessoa. */
  private static final Set<DeploymentEnvironment> SINK_ONLY =
      Set.of(
          DeploymentEnvironment.LOCAL,
          DeploymentEnvironment.TEST,
          DeploymentEnvironment.INTEGRATION);

  /** As únicas portas aceitas em {@link #SINK_ONLY}. */
  private static final Set<Class<?>> SINKS =
      Set.of(IntegrationSink.class, LocalEmailSink.class, LocalSmsSink.class);

  private @Nullable Environment environment;

  @Override
  public void setEnvironment(Environment environment) {
    this.environment = environment;
  }

  @Override
  public void postProcessBeanFactory(ConfigurableListableBeanFactory beanFactory) {
    Environment current = environment();
    check(
        isSinkOnly(current),
        isSinkEnabled(current),
        List.of(beanFactory.getBeanNamesForAnnotation(ProviderAdapter.class)));
  }

  /** Depois da inicialização, para alcançar também o objeto que sai de um {@code FactoryBean}. */
  @Override
  public Object postProcessAfterInitialization(Object bean, String beanName) {
    if (bean instanceof NotificationPort
        && !SINKS.contains(bean.getClass())
        && isSinkOnly(environment())) {
      throw new IllegalStateException(
          "Refusing to start: notification port ["
              + beanName
              + "] is not a sink, and only the sinks are accepted when "
              + LocalEnvironmentGuard.ENVIRONMENT_PROPERTY
              + " is integration, local or test.");
    }
    return bean;
  }

  private Environment environment() {
    if (environment == null) {
      throw new IllegalStateException("Environment not set on " + getClass().getSimpleName());
    }
    return environment;
  }

  /** Nome fora da lista de {@link DeploymentEnvironment} é recusado na leitura. */
  private static boolean isSinkOnly(Environment environment) {
    return DeploymentEnvironment.of(environment).filter(SINK_ONLY::contains).isPresent();
  }

  private static void check(boolean sinkOnly, boolean sinkEnabled, List<String> providerAdapters) {
    if (sinkEnabled && !sinkOnly) {
      throw new IllegalStateException(
          "Refusing to start: "
              + SINK_ENABLED
              + " is on, and the notification sink is accepted only when "
              + LocalEnvironmentGuard.ENVIRONMENT_PROPERTY
              + " is integration, local or test.");
    }
    if (sinkOnly && !providerAdapters.isEmpty()) {
      throw new IllegalStateException(
          "Refusing to start: notification provider adapters "
              + providerAdapters
              + " are not accepted when "
              + LocalEnvironmentGuard.ENVIRONMENT_PROPERTY
              + " is integration, local or test. Messages go only to the sink there.");
    }
  }

  /**
   * Se a propriedade do sink está ligada.
   *
   * @throws IllegalStateException se o valor não é {@code true} nem {@code false}, sem repeti-lo
   */
  public static boolean isSinkEnabled(Environment environment) {
    String value = environment.getProperty(SINK_ENABLED);
    if (value == null || value.equalsIgnoreCase("false")) {
      return false;
    }
    if (value.equalsIgnoreCase("true")) {
      return true;
    }
    throw new IllegalStateException(
        "Refusing to start: " + SINK_ENABLED + " must be true or false");
  }

  /** Se a aplicação roda no ambiente de integração. */
  public static boolean isIntegration(Environment environment) {
    return DeploymentEnvironment.of(environment)
        .filter(DeploymentEnvironment.INTEGRATION::equals)
        .isPresent();
  }
}
