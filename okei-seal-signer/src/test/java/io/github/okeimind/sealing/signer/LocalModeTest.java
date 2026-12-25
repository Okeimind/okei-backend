package io.github.okeimind.sealing.signer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Modo local é o perfil {@code local} ou {@code test} e o ambiente {@code local} ou {@code test},
 * os dois juntos. A tabela de casos repete, por literal, a do {@code LocalEnvironmentGuardTest} do
 * {@code okei-platform}; o critério é o mesmo e o código é separado.
 */
class LocalModeTest {

  /** Num ambiente implantado, completar o par ligaria o modo local. */
  private static final String OTHER_NAME =
      "Outside a development machine, give okei.environment a name other than local and test, and"
          + " activate neither profile.";

  private static Deployment deployment(String profiles, String environment) {
    Map<String, String> variables = new HashMap<>();
    if (profiles != null) {
      variables.put("OKEI_SIGNER_PROFILES", profiles);
    }
    if (environment != null) {
      variables.put("OKEI_ENVIRONMENT", environment);
    }
    return Deployment.from(SignerProperties.from(name -> null, variables));
  }

  @ParameterizedTest(name = "perfis [{0}], ambiente ''{1}''")
  @CsvSource({
    "local, production",
    "local, sandbox",
    "local, integration",
    "test, production",
    "test, sandbox",
    "validator test, sandbox",
    "'validator,test', sandbox",
    "local, unknown"
  })
  void localOrTestProfileWithAnotherEnvironmentIsRefused(String profiles, String environment) {
    assertThatThrownBy(() -> deployment(profiles, environment))
        .isInstanceOf(StartupRefusedException.class)
        .hasMessageContaining(OTHER_NAME)
        .hasMessageNotContaining(environment + "'");
  }

  @ParameterizedTest(name = "perfis [{0}], ambiente ''{1}''")
  @CsvSource({
    "'', local",
    "'', test",
    "validator, local",
    "validator, test",
    "api, test",
    "LOCAL, local"
  })
  void localOrTestEnvironmentWithoutTheProfileIsRefused(String profiles, String environment) {
    assertThatThrownBy(() -> deployment(profiles, environment))
        .isInstanceOf(StartupRefusedException.class)
        .hasMessageContaining(OTHER_NAME);
  }

  @ParameterizedTest(name = "perfis [{0}], ambiente ''{1}''")
  @CsvSource({
    "test, test",
    "test, local",
    "validator test, test",
    "local worker, local",
    "'local,worker', local",
    "local, local",
    "local, test"
  })
  void profileAndEnvironmentTogetherAreTheLocalMode(String profiles, String environment) {
    assertThat(deployment(profiles, environment)).isEqualTo(Deployment.LOCAL);
  }

  @ParameterizedTest(name = "perfis [{0}]")
  @ValueSource(
      strings = {"", "local", "test", "api", "worker", "seal", "validator", "local worker"})
  void theEnvironmentIsRequiredWithEveryProfile(String profiles) {
    assertThatThrownBy(() -> deployment(profiles, null))
        .isInstanceOf(StartupRefusedException.class)
        .hasMessage("Refusing to start: okei.environment is required");
  }

  @ParameterizedTest(name = "ambiente ''{0}''")
  @ValueSource(strings = {"", " ", "\t"})
  void blankEnvironmentIsRefused(String blank) {
    assertThatThrownBy(() -> deployment("local", blank))
        .hasMessage("Refusing to start: okei.environment is required");
  }

  /** Um erro de digitação não pode cair no ramo de "outro ambiente". */
  @ParameterizedTest(name = "ambiente ''{0}''")
  @ValueSource(strings = {"LOCAL", "Integration", "integration ", " production", "a b", "x\ny"})
  void environmentOutsideTheFormatIsRefusedWithoutTheValue(String environment) {
    assertThatThrownBy(() -> deployment("", environment))
        .hasMessage("Refusing to start: okei.environment is not a valid environment name");
    assertThatThrownBy(() -> deployment("local", environment))
        .hasMessage("Refusing to start: okei.environment is not a valid environment name");
  }

  @Test
  void otherEnvironmentsAreOutsideTheLocalMode() {
    assertThat(deployment("", "integration")).isEqualTo(Deployment.INTEGRATION);
    for (String environment : List.of("production", "sandbox", "staging", "unknown")) {
      assertThat(deployment("", environment)).isEqualTo(Deployment.OTHER);
      assertThat(deployment("seal-signer", environment)).isEqualTo(Deployment.OTHER);
      assertThat(deployment(null, environment)).isEqualTo(Deployment.OTHER);
    }
  }

  @Test
  void theSystemPropertyComesBeforeTheVariable() {
    Map<String, String> system =
        Map.of("okei.environment", "production", "okei.signer.profiles", "none");
    Map<String, String> variables =
        Map.of("OKEI_ENVIRONMENT", "local", "OKEI_SIGNER_PROFILES", "local");

    assertThat(Deployment.from(SignerProperties.from(system::get, variables)))
        .isEqualTo(Deployment.OTHER);
    assertThat(SignerProperties.variableName("okei.signer.pfx-package-file"))
        .isEqualTo("OKEI_SIGNER_PFX_PACKAGE_FILE");
  }
}
