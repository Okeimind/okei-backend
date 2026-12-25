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
 * Recusa a inicialização em qualquer combinação parcial do modo local e com dois papéis no mesmo
 * processo.
 *
 * <p>Modo local é o perfil {@code local} ou {@code test} ativo e, junto, {@code okei.environment}
 * igual a {@code local} ou {@code test} ({@link #isLocalMode}). É o único critério para ligar um
 * adaptador local ou desligar uma guarda. A subida é recusada quando:
 *
 * <ul>
 *   <li>{@code okei.environment} não existe ou está em branco, em qualquer perfil. Nenhum {@code
 *       application*.yml} do artefato define a propriedade: ela vem do comando de execução ou da
 *       implantação, e a mensagem de recusa nunca traz o valor;
 *   <li>{@code okei.environment} não é um dos nomes de {@link DeploymentEnvironment}, escrito sem
 *       maiúscula nem espaço;
 *   <li>o perfil {@code local} ou {@code test} está ativo e {@code okei.environment} é outro valor
 *       ou não existe;
 *   <li>{@code okei.environment} é {@code local} ou {@code test} e nenhum dos dois perfis está
 *       ativo;
 *   <li>há um bean anotado com {@link LocalAdapter} fora do modo local;
 *   <li>dois perfis de papel estão ativos, ou são os perfis padrão sem nenhum ativo, em qualquer
 *       ambiente. Cada papel tem as próprias credenciais e o próprio usuário do banco, e um
 *       processo com dois juntaria, por exemplo, as rotas públicas e o acesso à fila.
 * </ul>
 *
 * <p>Roda como {@link BeanFactoryPostProcessor}, antes de qualquer bean da aplicação ser criado.
 */
public final class LocalEnvironmentGuard implements BeanFactoryPostProcessor, EnvironmentAware {

  public static final String ENVIRONMENT_PROPERTY = DeploymentEnvironment.PROPERTY;

  private static final Set<DeploymentEnvironment> LOCAL_ENVIRONMENTS =
      Set.of(DeploymentEnvironment.LOCAL, DeploymentEnvironment.TEST);

  private static final Set<String> LOCAL_PROFILES = Set.of("local", "test");

  /** Perfis de papel. O {@code ops} tem a própria recusa, em qualquer ambiente. */
  static final Set<String> ROLES = Set.of("api", "worker", "seal", "validator");

  private @Nullable Environment environment;

  /**
   * Indica se o valor de {@code okei.environment} é {@code local} ou {@code test}. Sozinho, não
   * decide nada fora desta classe: quem desliga uma guarda usa {@link #isLocalMode}.
   */
  private static boolean isLocalEnvironment(@Nullable String okeiEnvironment) {
    return DeploymentEnvironment.of(okeiEnvironment)
        .filter(LOCAL_ENVIRONMENTS::contains)
        .isPresent();
  }

  private static List<String> localProfiles(Environment environment) {
    return Arrays.stream(environment.getActiveProfiles()).filter(LOCAL_PROFILES::contains).toList();
  }

  /**
   * Indica se a aplicação roda em modo local: o perfil {@code local} ou {@code test} está ativo e,
   * junto, {@code okei.environment} é {@code local} ou {@code test}. Só nesse modo uma guarda pode
   * ser desligada ou um adaptador local pode existir; qualquer combinação parcial é recusada na
   * subida por esta classe.
   */
  public static boolean isLocalMode(Environment environment) {
    return isLocalMode(environment.getProperty(ENVIRONMENT_PROPERTY), localProfiles(environment));
  }

  private static boolean isLocalMode(
      @Nullable String okeiEnvironment, Collection<String> localProfiles) {
    return isLocalEnvironment(okeiEnvironment) && !localProfiles.isEmpty();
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
    List<String> localAdapters = List.of(beanFactory.getBeanNamesForAnnotation(LocalAdapter.class));
    check(environment.getProperty(ENVIRONMENT_PROPERTY), localProfiles(environment), localAdapters);
    checkSingleRole(effectiveProfiles(environment));
  }

  /**
   * Perfis que valem na subida: os ativos ou, sem nenhum, os de {@code spring.profiles.default}.
   */
  private static List<String> effectiveProfiles(Environment environment) {
    String[] active = environment.getActiveProfiles();
    return List.of(active.length > 0 ? active : environment.getDefaultProfiles());
  }

  /** Falha com mais de um papel no mesmo processo. */
  static void checkSingleRole(Collection<String> profiles) {
    List<String> roles = profiles.stream().filter(ROLES::contains).distinct().sorted().toList();
    if (roles.size() > 1) {
      throw new IllegalStateException(
          "Refusing to start: a process runs a single role, and the profiles "
              + String.join(", ", roles)
              + " are active together. Start one process per role.");
    }
  }

  /**
   * Falha sem {@code okei.environment}, com um valor fora da lista de {@link DeploymentEnvironment}
   * e em cada combinação parcial: perfil local sem o ambiente local, ambiente local sem o perfil
   * local, ou adaptador local fora do modo local.
   */
  static void check(
      @Nullable String okeiEnvironment,
      Collection<String> localProfiles,
      Collection<String> localAdapters) {
    if (DeploymentEnvironment.of(okeiEnvironment).isEmpty()) {
      throw new IllegalStateException(
          "Refusing to start: "
              + ENVIRONMENT_PROPERTY
              + " is required in every profile. Pass it on the command line or in the deployment"
              + " (OKEI_ENVIRONMENT); no application*.yml of the artifact sets it.");
    }
    String shown = "'" + okeiEnvironment + "'";
    if (!localProfiles.isEmpty() && !isLocalEnvironment(okeiEnvironment)) {
      throw refusal(
          ENVIRONMENT_PROPERTY
              + " is "
              + shown
              + ", but local profiles "
              + localProfiles
              + " are active");
    }
    if (isLocalEnvironment(okeiEnvironment) && localProfiles.isEmpty()) {
      throw refusal(
          ENVIRONMENT_PROPERTY
              + " is "
              + shown
              + ", but neither the local nor the test profile is active");
    }
    if (!localAdapters.isEmpty() && !isLocalMode(okeiEnvironment, localProfiles)) {
      throw refusal(
          ENVIRONMENT_PROPERTY
              + " is "
              + shown
              + ", but local adapters "
              + localAdapters
              + " are loaded outside the local mode");
    }
  }

  /**
   * A saída que serve a um ambiente implantado vem primeiro. Quem chama a homologação de {@code
   * test} e completa o par desliga as guardas dela.
   */
  private static IllegalStateException refusal(String reason) {
    return new IllegalStateException(
        "Refusing to start: "
            + reason
            + ". Outside a development machine, give "
            + ENVIRONMENT_PROPERTY
            + " a name other than local and test, and activate neither profile. Only a development"
            + " machine runs the local mode, with the local or test profile and one of the two"
            + " names.");
  }
}
