package io.github.okeimind.shared.outbound;

import io.github.okeimind.shared.LocalEnvironmentGuard;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.EnvironmentAware;
import org.springframework.core.env.Environment;

/**
 * Recusa a subida, em qualquer papel, com a liberação do loopback ligada fora do modo local ({@link
 * LocalEnvironmentGuard#isLocalMode}). Fora dele só valem a propriedade ausente e o valor {@code
 * false}; a mensagem nomeia a propriedade e nunca traz o valor. Nenhum {@code application*.yml} do
 * artefato define a propriedade: ela vem do comando de execução.
 *
 * <p>Roda antes de qualquer bean, também nos papéis sem cliente de saída.
 */
public final class LoopbackReleaseGuard implements BeanFactoryPostProcessor, EnvironmentAware {

  public static final String PROPERTY = "okei.outbound.allow-loopback";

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
    check(environment);
  }

  static void check(Environment environment) {
    if (LocalEnvironmentGuard.isLocalMode(environment)) {
      return;
    }
    // O Binder lê a propriedade em todas as formas que a configuração aceita, inclusive variável de
    // ambiente; é a mesma leitura do OutboundProperties.
    String value = Binder.get(environment).bind(PROPERTY, String.class).orElse("false");
    if (!value.strip().equalsIgnoreCase("false")) {
      throw new IllegalStateException(
          "Refusing to start: "
              + PROPERTY
              + " is accepted only in the local mode (the local or test profile and "
              + LocalEnvironmentGuard.ENVIRONMENT_PROPERTY
              + " set to local or test, together).");
    }
  }
}
