package io.github.okeimind.shared;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.OkeiApplication;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.support.GenericApplicationContext;

/** O perfil local e os adaptadores locais só sobem com okei.environment local ou test. */
class LocalEnvironmentGuardTest {

  /** Sem banco: a inicialização não pode depender do Compose. */
  private static final String[] WITHOUT_DATABASE = {
    "spring.flyway.enabled=false",
    "OKEI_DB_API_PASSWORD=unused",
    "OKEI_DB_ADMIN_PASSWORD=unused",
    "OKEI_KEYSTORE_DB_ADMIN_PASSWORD=unused",
    "OKEI_S3_ACCESS_KEY=unused",
    "OKEI_S3_SECRET_KEY=unused"
  };

  @LocalAdapter
  static final class FakeLocalAdapter {}

  private static SpringApplicationBuilder application(String... profiles) {
    return new SpringApplicationBuilder(OkeiApplication.class)
        .web(WebApplicationType.NONE)
        .profiles(profiles)
        .properties(WITHOUT_DATABASE);
  }

  @Test
  void localProfileRefusesToStartInProduction() {
    assertThatThrownBy(() -> application("local").run("--okei.environment=production").close())
        .hasStackTraceContaining("Refusing to start: okei.environment is 'production'")
        .hasStackTraceContaining("local profiles [local]");
  }

  @Test
  void localProfileStartsInTheLocalEnvironment() {
    try (ConfigurableApplicationContext context = application("local").run()) {
      assertThat(context.getEnvironment().getProperty("okei.environment")).isEqualTo("local");
      assertThat(context.getEnvironment().getActiveProfiles()).containsExactly("local");
    }
  }

  @Test
  void localAdapterRefusesToStartOutsideLocalAndTest() {
    SpringApplicationBuilder builder =
        application("api")
            .initializers(context ->
                ((GenericApplicationContext) context)
                    .registerBean("fakeLocalAdapter", FakeLocalAdapter.class));

    assertThatThrownBy(() -> builder.run("--okei.environment=production").close())
        .hasStackTraceContaining("local adapters [fakeLocalAdapter]");
  }

  @Test
  void roleProfilesStartWithoutAnyEnvironment() {
    try (ConfigurableApplicationContext context = application("api").run()) {
      assertThat(context.getEnvironment().getProperty("okei.environment")).isNull();
    }
  }

  @Test
  void checkAcceptsOnlyLocalAndTestWhenSomethingLocalIsLoaded() {
    assertThatCode(() -> LocalEnvironmentGuard.check(null, List.of(), List.of()))
        .doesNotThrowAnyException();
    assertThatCode(() -> LocalEnvironmentGuard.check("production", List.of(), List.of()))
        .doesNotThrowAnyException();
    assertThatCode(() -> LocalEnvironmentGuard.check("local", List.of("local"), List.of("kms")))
        .doesNotThrowAnyException();
    assertThatCode(() -> LocalEnvironmentGuard.check("test", List.of("test"), List.of()))
        .doesNotThrowAnyException();

    assertThatThrownBy(() -> LocalEnvironmentGuard.check(null, List.of("local"), List.of()))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("okei.environment is not set");
    assertThatThrownBy(() -> LocalEnvironmentGuard.check("sandbox", List.of(), List.of("kms")))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("'sandbox'");
    assertThatThrownBy(() -> LocalEnvironmentGuard.check("LOCAL", List.of("local"), List.of()))
        .isInstanceOf(IllegalStateException.class);
  }
}
