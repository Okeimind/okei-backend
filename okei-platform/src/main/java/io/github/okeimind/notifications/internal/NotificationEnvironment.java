package io.github.okeimind.notifications.internal;

import io.github.okeimind.notifications.ProviderAdapter;
import io.github.okeimind.shared.LocalEnvironmentGuard;
import java.util.List;
import java.util.Set;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.context.EnvironmentAware;
import org.springframework.core.env.Environment;

/**
 * Onde cada adaptador de notificação pode subir, pelo valor de {@code okei.environment}:
 *
 * <ul>
 *   <li>a propriedade {@value #SINK_ENABLED} ligada só é aceita com {@code local}, {@code test} ou
 *       {@code integration}, e o sink dela só sobe com {@code integration};
 *   <li>um adaptador de provedor real ({@link ProviderAdapter}) é recusado nesses três valores.
 * </ul>
 *
 * <p>Vale em todos os papéis e roda antes de qualquer bean da aplicação ser criado. A mensagem de
 * recusa nomeia a propriedade ou o bean e nunca traz o valor.
 */
public final class NotificationEnvironment implements BeanFactoryPostProcessor, EnvironmentAware {

  /** Liga o sink do ambiente de integração. */
  public static final String SINK_ENABLED = "okei.notifications.integration-sink.enabled";

  /** Valores de {@code okei.environment} em que nenhuma mensagem sai para uma pessoa. */
  private static final Set<String> SINK_ONLY =
      Set.of("local", "test", LocalEnvironmentGuard.INTEGRATION_ENVIRONMENT);

  private @Nullable Environment environment;

  @Override
  public void setEnvironment(Environment environment) {
    this.environment = environment;
  }

  @Override
  public void postProcessBeanFactory(ConfigurableListableBeanFactory beanFactory) {
    if (environment == null) {
      throw new IllegalStateException("Environment not set on " + getClass().getSimpleName());
    }
    check(
        environment.getProperty(LocalEnvironmentGuard.ENVIRONMENT_PROPERTY),
        isSinkEnabled(environment),
        List.of(beanFactory.getBeanNamesForAnnotation(ProviderAdapter.class)));
  }

  static void check(
      @Nullable String okeiEnvironment, boolean sinkEnabled, List<String> providerAdapters) {
    boolean sinkOnly = okeiEnvironment != null && SINK_ONLY.contains(okeiEnvironment);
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
    return LocalEnvironmentGuard.INTEGRATION_ENVIRONMENT.equals(
        environment.getProperty(LocalEnvironmentGuard.ENVIRONMENT_PROPERTY));
  }
}
