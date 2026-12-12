package io.github.okeimind.shared;

import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.context.EnvironmentAware;
import org.springframework.core.env.Environment;

/**
 * Recusa a inicialização quando algo local está carregado fora dos ambientes local e de teste.
 *
 * <p>Algo local é o perfil {@code local} ou {@code test} ativo, ou um bean anotado com {@link
 * LocalAdapter}. Nesse caso {@code okei.environment} precisa ser {@code local} ou {@code test}.
 * Nenhum perfil além do {@code local} define {@code okei.environment}; sem valor, a propriedade não
 * libera nada local.
 *
 * <p>Roda como {@link BeanFactoryPostProcessor}, antes de qualquer bean da aplicação ser criado.
 */
public final class LocalEnvironmentGuard implements BeanFactoryPostProcessor, EnvironmentAware {

  public static final String ENVIRONMENT_PROPERTY = "okei.environment";

  private static final Set<String> LOCAL_ENVIRONMENTS = Set.of("local", "test");

  private @Nullable Environment environment;

  /**
   * Indica se o valor de {@code okei.environment} é {@code local} ou {@code test}. Sozinho, não
   * decide nada fora desta classe: quem desliga uma guarda usa {@link #isLocalMode}.
   */
  private static boolean isLocalEnvironment(@Nullable String okeiEnvironment) {
    return okeiEnvironment != null && LOCAL_ENVIRONMENTS.contains(okeiEnvironment);
  }

  /**
   * Indica se a aplicação roda em modo local: o perfil {@code local} ou {@code test} está ativo e,
   * junto, {@code okei.environment} é {@code local} ou {@code test}. Só nesse modo uma guarda pode
   * ser desligada; qualquer outra combinação mantém as guardas de produção. A combinação inversa
   * (perfil local com outro ambiente) já é recusada na subida por esta classe.
   */
  public static boolean isLocalMode(Environment environment) {
    return isLocalEnvironment(environment.getProperty(ENVIRONMENT_PROPERTY))
        && Arrays.stream(environment.getActiveProfiles()).anyMatch(LOCAL_ENVIRONMENTS::contains);
  }

  @Override
  public void setEnvironment(Environment environment) {
    this.environment = environment;
  }

  @Override
  public void postProcessBeanFactory(ConfigurableListableBeanFactory beanFactory) {
    if (environment == null) {
      throw new IllegalStateException("Environment not set on " + getClass().getSimpleName());
    }
    List<String> localProfiles =
        Arrays.stream(environment.getActiveProfiles())
            .filter(LOCAL_ENVIRONMENTS::contains)
            .toList();
    List<String> localAdapters = List.of(beanFactory.getBeanNamesForAnnotation(LocalAdapter.class));
    check(environment.getProperty(ENVIRONMENT_PROPERTY), localProfiles, localAdapters);
  }

  /**
   * Falha se há perfil local ativo ou adaptador local carregado e o ambiente não é {@code local}
   * nem {@code test}.
   */
  static void check(
      @Nullable String okeiEnvironment,
      Collection<String> localProfiles,
      Collection<String> localAdapters) {
    if (localProfiles.isEmpty() && localAdapters.isEmpty()) {
      return;
    }
    if (okeiEnvironment != null && LOCAL_ENVIRONMENTS.contains(okeiEnvironment)) {
      return;
    }
    throw new IllegalStateException(
        "Refusing to start: "
            + ENVIRONMENT_PROPERTY
            + " is "
            + (okeiEnvironment == null ? "not set" : "'" + okeiEnvironment + "'")
            + ", but local profiles "
            + localProfiles
            + " or local adapters "
            + localAdapters
            + " are loaded. Local adapters run only with "
            + ENVIRONMENT_PROPERTY
            + " set to local or test.");
  }
}
