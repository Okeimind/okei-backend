package io.github.okeimind.ops.cli;

import java.util.Arrays;
import java.util.List;
import java.util.Set;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.context.EnvironmentAware;
import org.springframework.core.Ordered;
import org.springframework.core.PriorityOrdered;
import org.springframework.core.env.Environment;

/**
 * Recusa a subida do perfil {@code ops} junto de {@code api}, {@code worker}, {@code seal} ou
 * {@code validator}, e fora da ferramenta ({@link OpsTool}). Roda antes de qualquer bean da
 * aplicação ser criado. A mensagem nomeia os perfis.
 */
final class OpsProfileGuard implements BeanFactoryPostProcessor, EnvironmentAware, PriorityOrdered {

  /** Perfis de papel que não sobem junto do {@code ops}. */
  static final Set<String> ROLE_PROFILES = Set.of("api", "worker", "seal", "validator");

  private @Nullable Environment environment;

  @Override
  public void setEnvironment(Environment environment) {
    this.environment = environment;
  }

  @Override
  public int getOrder() {
    return Ordered.HIGHEST_PRECEDENCE;
  }

  @Override
  public void postProcessBeanFactory(ConfigurableListableBeanFactory beanFactory) {
    if (environment == null) {
      throw new IllegalStateException("Environment not set on " + getClass().getSimpleName());
    }
    boolean tool =
        beanFactory.getBeanNamesForType(OpsToolApplication.class, false, false).length > 0;
    check(List.of(environment.getActiveProfiles()), tool);
  }

  static void check(List<String> activeProfiles, boolean startedByTheTool) {
    List<String> roles =
        activeProfiles.stream().filter(ROLE_PROFILES::contains).sorted().distinct().toList();
    if (!roles.isEmpty()) {
      throw new OpsProfileRefusedException(
          "Refusing to start: the ops profile does not run together with the "
              + String.join(", ", roles)
              + (roles.size() == 1 ? " profile" : " profiles")
              + " (active profiles: "
              + String.join(", ", Arrays.asList(activeProfiles.toArray(String[]::new)))
              + ").");
    }
    if (!startedByTheTool) {
      throw new OpsProfileRefusedException(
          "Refusing to start: the ops profile starts only through the operations tool"
              + " (io.github.okeimind.ops.cli.OpsTool).");
    }
  }

  /** Recusa da subida do perfil, com mensagem sem dado de configuração. */
  static final class OpsProfileRefusedException extends IllegalStateException {

    private static final long serialVersionUID = 1L;

    OpsProfileRefusedException(String message) {
      super(message);
    }
  }
}
