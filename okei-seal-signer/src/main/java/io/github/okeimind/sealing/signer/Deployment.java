package io.github.okeimind.sealing.signer;

import java.util.Arrays;
import java.util.List;
import java.util.Set;

/**
 * Onde o processo roda, decidido na subida por duas propriedades lidas juntas: {@value
 * #ENVIRONMENT_PROPERTY} e {@value #PROFILES_PROPERTY}.
 *
 * <p>Modo local é o perfil {@code local} ou {@code test} ativo e, junto, o ambiente {@code local}
 * ou {@code test}. É o único critério para ligar um adaptador local. Só um dos dois lados, ou a
 * falta do ambiente, recusa a subida.
 */
enum Deployment {
  LOCAL,
  INTEGRATION,
  /** Todo ambiente que não é local nem de integração, como staging e produção. */
  OTHER;

  static final String ENVIRONMENT_PROPERTY = "okei.environment";
  static final String PROFILES_PROPERTY = "okei.signer.profiles";

  private static final Set<String> LOCAL_NAMES = Set.of("local", "test");
  private static final String NAME_PATTERN = "[a-z][a-z0-9-]*";

  /** Lê as duas propriedades; os perfis são separados por vírgula ou espaço. */
  static Deployment from(SignerProperties properties) {
    String profiles = properties.optional(PROFILES_PROPERTY).orElse("");
    return resolve(
        properties.optional(ENVIRONMENT_PROPERTY).orElse(""),
        Arrays.stream(profiles.split("[,\\s]+")).filter(name -> !name.isEmpty()).toList());
  }

  /**
   * Resolve o ambiente.
   *
   * @throws StartupRefusedException sem ambiente, com ambiente fora do formato ou em toda
   *     combinação parcial do modo local
   */
  static Deployment resolve(String environment, List<String> profiles) {
    if (environment.isBlank()) {
      throw new StartupRefusedException(ENVIRONMENT_PROPERTY + " is required");
    }
    if (!environment.matches(NAME_PATTERN)) {
      throw new StartupRefusedException(ENVIRONMENT_PROPERTY + " is not a valid environment name");
    }
    boolean localEnvironment = LOCAL_NAMES.contains(environment);
    boolean localProfile = profiles.stream().anyMatch(LOCAL_NAMES::contains);
    if (localEnvironment != localProfile) {
      // A saída de um ambiente implantado vem primeiro: completar o par ligaria o modo local nele.
      throw new StartupRefusedException(
          ENVIRONMENT_PROPERTY
              + " and "
              + PROFILES_PROPERTY
              + " disagree about the local mode. Outside a development machine, give "
              + ENVIRONMENT_PROPERTY
              + " a name other than local and test, and activate neither profile. Only a"
              + " development machine runs the local mode, with the local or test profile and one"
              + " of the two names");
    }
    if (localEnvironment) {
      return LOCAL;
    }
    return environment.equals("integration") ? INTEGRATION : OTHER;
  }
}
