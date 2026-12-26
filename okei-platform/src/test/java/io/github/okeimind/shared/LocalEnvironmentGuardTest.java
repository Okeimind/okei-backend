package io.github.okeimind.shared;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.OkeiApplication;
import io.github.okeimind.shared.pdf.gate.TestPdfGate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;

/**
 * Modo local é o perfil {@code local} ou {@code test} e {@code okei.environment} {@code local} ou
 * {@code test}, os dois juntos. Cada combinação parcial sobe a aplicação de verdade e espera a
 * recusa; os controles com os dois juntos sobem.
 */
class LocalEnvironmentGuardTest {

  @LocalAdapter
  static final class FakeLocalAdapter {}

  /** Num ambiente implantado, completar o par ligaria o modo local. */
  private static final String OTHER_NAME =
      "Outside a development machine, give okei.environment a name other than local and test, and"
          + " activate neither profile.";

  private static SpringApplicationBuilder application(String... profiles) {
    return new SpringApplicationBuilder(OkeiApplication.class)
        .web(WebApplicationType.NONE)
        .profiles(profiles)
        // Sem banco: a inicialização não pode depender do Compose
        .properties("spring.flyway.enabled=false")
        .properties(TestEnvironments.UNUSED_LOCAL_CREDENTIALS)
        .properties(TestPdfGate.properties());
  }

  private static SpringApplicationBuilder withLocalAdapter(SpringApplicationBuilder builder) {
    return builder.initializers(context ->
        ((GenericApplicationContext) context)
            .registerBean("fakeLocalAdapter", FakeLocalAdapter.class));
  }

  private static String[] arguments(String okeiEnvironment) {
    List<String> arguments = new ArrayList<>();
    if (!okeiEnvironment.isEmpty()) {
      arguments.add("--okei.environment=" + okeiEnvironment);
    }
    return arguments.toArray(String[]::new);
  }

  private static String[] profiles(String profiles) {
    return profiles.isBlank() ? new String[0] : profiles.split(" ");
  }

  // Primeira combinação: perfil local ou test com outro ambiente, ou sem ambiente

  @ParameterizedTest(name = "perfis [{0}], okei.environment=''{1}''")
  @CsvSource({
    "local, production",
    "local, staging",
    "test, production",
    "test, staging",
    "validator test, staging"
  })
  void localOrTestProfileWithAnotherEnvironmentRefusesToStart(
      String profiles, String okeiEnvironment) {
    SpringApplicationBuilder builder = application(profiles(profiles));

    assertThatThrownBy(() -> builder.run(arguments(okeiEnvironment)).close())
        .hasStackTraceContaining("Refusing to start: okei.environment is")
        .hasStackTraceContaining("but local profiles")
        .hasStackTraceContaining(OTHER_NAME);
  }

  // Segunda combinação: ambiente local ou test sem o perfil local ou test

  @ParameterizedTest(name = "perfis [{0}], okei.environment={1}")
  @CsvSource({"'', local", "'', test", "validator, local", "validator, test", "api, test"})
  void localOrTestEnvironmentWithoutTheProfileRefusesToStart(
      String profiles, String okeiEnvironment) {
    SpringApplicationBuilder builder = application(profiles(profiles));

    assertThatThrownBy(() -> builder.run(arguments(okeiEnvironment)).close())
        .hasStackTraceContaining(
            "Refusing to start: okei.environment is '"
                + okeiEnvironment
                + "', but neither the local nor the test profile is active. "
                + OTHER_NAME);
  }

  // Terceira combinação: bean @LocalAdapter fora do modo local

  @ParameterizedTest(name = "perfis [{0}], okei.environment=''{1}''")
  @CsvSource({"validator, production", "validator, staging", "'', staging", "'', production"})
  void localAdapterOutsideTheLocalModeRefusesToStart(String profiles, String okeiEnvironment) {
    SpringApplicationBuilder builder = withLocalAdapter(application(profiles(profiles)));

    assertThatThrownBy(() -> builder.run(arguments(okeiEnvironment)).close())
        .hasStackTraceContaining("local adapters [fakeLocalAdapter] are loaded outside")
        .hasStackTraceContaining(OTHER_NAME);
  }

  // Controles: perfil e ambiente locais juntos

  @ParameterizedTest(name = "perfis [{0}], okei.environment={1}")
  @CsvSource({"test, test", "test, local", "validator test, test", "local, local", "local, test"})
  void profileAndEnvironmentTogetherStartWithALocalAdapter(
      String profiles, String okeiEnvironment) {
    SpringApplicationBuilder builder = withLocalAdapter(application(profiles(profiles)));

    try (ConfigurableApplicationContext context = builder.run(arguments(okeiEnvironment))) {
      assertThat(context.getEnvironment().getProperty("okei.environment"))
          .isEqualTo(okeiEnvironment);
      assertThat(LocalEnvironmentGuard.isLocalMode(context.getEnvironment())).isTrue();
      assertThat(context.containsBean("fakeLocalAdapter")).isTrue();
    }
  }

  // Ambiente obrigatório em toda subida

  /** Ambiente com as variáveis do sistema trocadas pelas do teste, como no comando de execução. */
  private static StandardEnvironment withVariables(Map<String, Object> variables) {
    StandardEnvironment environment = new StandardEnvironment();
    environment
        .getPropertySources()
        .replace(
            StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
            new SystemEnvironmentPropertySource(
                StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, variables));
    return environment;
  }

  @ParameterizedTest(name = "perfis [{0}]")
  @ValueSource(
      strings = {"", "local", "test", "api", "worker", "seal", "validator", "local worker"})
  void startWithoutTheEnvironmentIsRefusedInEveryProfile(String profiles) {
    SpringApplicationBuilder builder =
        application(profiles(profiles)).environment(withVariables(Map.of()));

    assertThatThrownBy(() -> builder.run().close())
        .hasStackTraceContaining(
            "Refusing to start: okei.environment is required in every profile");
  }

  @ParameterizedTest(name = "okei.environment=''{0}''")
  @ValueSource(strings = {"", " ", "\t"})
  void blankEnvironmentIsRefusedAndTheMessageCarriesNoValue(String blank) {
    SpringApplicationBuilder builder =
        application("local").environment(withVariables(Map.of("OKEI_ENVIRONMENT", blank)));

    assertThatThrownBy(() -> builder.run().close())
        .hasStackTraceContaining("okei.environment is required in every profile")
        .satisfies(error ->
            assertThat(error.getMessage() + String.valueOf(error.getCause()))
                .doesNotContain("'" + blank + "'"));
  }

  /** Um nome parecido não conta como outro ambiente, em papel nenhum. */
  @ParameterizedTest(name = "perfis [{0}], OKEI_ENVIRONMENT=''{1}''")
  @CsvSource({
    "worker, INTEGRATION",
    "worker, 'integration '",
    "api, ' integration'",
    "seal, Production",
    "validator, prod",
    "'', sandbox",
    "local, Local",
    "test, 'test '"
  })
  void environmentOutsideTheListIsRefusedInEveryRole(String profiles, String okeiEnvironment) {
    SpringApplicationBuilder builder =
        application(profiles(profiles))
            .environment(withVariables(Map.of("OKEI_ENVIRONMENT", okeiEnvironment)));

    assertThatThrownBy(() -> builder.run().close())
        .hasStackTraceContaining(
            "Refusing to start: okei.environment must be exactly one of local, test, integration,"
                + " staging, production");
  }

  @Test
  void localProfileWithoutTheVariableIsRefused() {
    SpringApplicationBuilder builder =
        application("local").environment(withVariables(Map.of("PATH", "/usr/bin")));

    assertThatThrownBy(() -> builder.run().close())
        .hasStackTraceContaining("okei.environment is required in every profile");
  }

  @Test
  void localProfileWithTheVariableOnTheCommandStartsInTheLocalMode() {
    SpringApplicationBuilder builder =
        application("local").environment(withVariables(Map.of("OKEI_ENVIRONMENT", "local")));

    try (ConfigurableApplicationContext context = builder.run()) {
      assertThat(context.getEnvironment().getProperty("okei.environment")).isEqualTo("local");
      assertThat(context.getEnvironment().getActiveProfiles()).containsExactly("local");
      assertThat(LocalEnvironmentGuard.isLocalMode(context.getEnvironment())).isTrue();
    }
  }

  @ParameterizedTest(name = "okei.environment={0}, perfis {1}")
  @CsvSource({"local, local worker api", "production, worker api", "integration, worker api"})
  void twoRolesInTheSameProcessAreRefusedInAnyEnvironmentAndTheMessageNamesThem(
      String okeiEnvironment, String profiles) {
    SpringApplicationBuilder builder =
        application(profiles(profiles))
            .environment(withVariables(Map.of("OKEI_ENVIRONMENT", okeiEnvironment)));

    assertThatThrownBy(() -> builder.run().close())
        .hasStackTraceContaining(
            "Refusing to start: a process runs a single role, and the profiles api, worker are"
                + " active together");
  }

  /** Sem perfil ativo valem os de spring.profiles.default, e a recusa é a mesma. */
  @Test
  void twoRolesAsDefaultProfilesAreRefused() {
    SpringApplicationBuilder builder = application();

    assertThatThrownBy(() ->
            builder
                .run("--okei.environment=production", "--spring.profiles.default=worker,api")
                .close())
        .hasStackTraceContaining("the profiles api, worker are active together");
  }

  /** Com um perfil ativo, os padrão não valem e não contam. */
  @Test
  void defaultProfilesDoNotCountWithAnActiveProfile() {
    try (ConfigurableApplicationContext context =
        application("validator")
            .run("--okei.environment=production", "--spring.profiles.default=worker,api")) {
      assertThat(context.getEnvironment().getActiveProfiles()).containsExactly("validator");
    }
  }

  @Test
  void checkRefusesEveryPairOfRolesAndAcceptsOneOrNone() {
    List<String> roles = List.of("api", "worker", "seal", "validator");
    for (String role : roles) {
      assertThatCode(() -> LocalEnvironmentGuard.checkSingleRole(List.of("local", role)))
          .as(role)
          .doesNotThrowAnyException();
      for (String other : roles) {
        if (!other.equals(role)) {
          assertThatThrownBy(() -> LocalEnvironmentGuard.checkSingleRole(List.of(role, other)))
              .as(role + " " + other)
              .isInstanceOf(IllegalStateException.class)
              .hasMessageContaining(role)
              .hasMessageContaining(other);
        }
      }
    }
    for (List<String> without : List.of(List.<String>of(), List.of("local"), List.of("ops"))) {
      assertThatCode(() -> LocalEnvironmentGuard.checkSingleRole(without))
          .doesNotThrowAnyException();
    }
  }

  @Test
  void workerProfileWithoutTheEnvironmentIsRefused() {
    SpringApplicationBuilder builder = application("worker").environment(withVariables(Map.of()));

    assertThatThrownBy(() -> builder.run().close())
        .hasStackTraceContaining("okei.environment is required in every profile");
  }

  @Test
  void roleProfileWithAnEnvironmentStartsOutsideTheLocalMode() {
    try (ConfigurableApplicationContext context =
        application("validator").run("--okei.environment=production")) {
      assertThat(context.getEnvironment().getProperty("okei.environment")).isEqualTo("production");
      assertThat(LocalEnvironmentGuard.isLocalMode(context.getEnvironment())).isFalse();
    }
  }

  @Test
  void checkRefusesEveryPartialCombination() {
    assertThatThrownBy(() -> LocalEnvironmentGuard.check(null, List.of(), List.of()))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("okei.environment is required in every profile");
    assertThatThrownBy(() -> LocalEnvironmentGuard.check(" ", List.of("local"), List.of()))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("okei.environment is required in every profile");
    assertThatCode(() -> LocalEnvironmentGuard.check("production", List.of(), List.of()))
        .doesNotThrowAnyException();
    assertThatCode(() -> LocalEnvironmentGuard.check("local", List.of("local"), List.of("kms")))
        .doesNotThrowAnyException();
    assertThatCode(() -> LocalEnvironmentGuard.check("test", List.of("test"), List.of()))
        .doesNotThrowAnyException();

    assertThatThrownBy(() -> LocalEnvironmentGuard.check(null, List.of("local"), List.of()))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("okei.environment is required in every profile");
    assertThatThrownBy(() -> LocalEnvironmentGuard.check("LOCAL", List.of("local"), List.of()))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("okei.environment must be exactly one of");
    assertThatThrownBy(() -> LocalEnvironmentGuard.check("test", List.of(), List.of()))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("neither the local nor the test profile");
    assertThatThrownBy(() -> LocalEnvironmentGuard.check("local", List.of(), List.of("kms")))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("neither the local nor the test profile");
    assertThatThrownBy(() -> LocalEnvironmentGuard.check("staging", List.of(), List.of("kms")))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("local adapters [kms] are loaded outside the local mode");
    assertThatThrownBy(() -> LocalEnvironmentGuard.check("production", List.of(), List.of("kms")))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("local adapters [kms]");
  }
}
