package io.github.okeimind.notifications.adapters.sink;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.OkeiApplication;
import io.github.okeimind.notifications.Accepted;
import io.github.okeimind.notifications.NotificationChannel;
import io.github.okeimind.notifications.NotificationPort;
import io.github.okeimind.notifications.NotificationProvider;
import io.github.okeimind.notifications.NotificationRequest;
import io.github.okeimind.notifications.ProviderAdapter;
import io.github.okeimind.notifications.internal.NotificationsAutoConfiguration;
import io.github.okeimind.shared.LocalAdapter;
import io.github.okeimind.shared.LocalEnvironmentGuard;
import io.github.okeimind.shared.UuidV7Generator;
import io.github.okeimind.shared.pdf.gate.TestPdfGate;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.FactoryBean;
import org.springframework.beans.factory.support.RootBeanDefinition;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.core.env.MapPropertySource;

/**
 * Onde cada sink e cada adaptador de provedor podem subir. Os casos usam as classes de montagem do
 * módulo com a guarda global do ambiente; os da aplicação inteira conferem que ela as carrega.
 */
class SinkAdapterGuardTest {

  private static final String ENABLED = "okei.notifications.integration-sink.enabled=true";

  private static final String REFUSED_SINK =
      "Refusing to start: okei.notifications.integration-sink.enabled is on, and the notification"
          + " sink is accepted only when okei.environment is integration, local or test.";

  private static ApplicationContextRunner context(String profiles, String... properties) {
    return new ApplicationContextRunner()
        .withPropertyValues("spring.profiles.active=" + profiles)
        .withPropertyValues(properties)
        .withBean(Clock.class, Clock::systemUTC)
        .withBean(UuidV7Generator.class, () -> new UuidV7Generator(Clock.systemUTC()))
        .withBean(LocalEnvironmentGuard.class)
        .withConfiguration(
            AutoConfigurations.of(
                NotificationsAutoConfiguration.class,
                LocalSinkAutoConfiguration.class,
                IntegrationSinkAutoConfiguration.class));
  }

  private static ApplicationContextRunner integration(String... properties) {
    return context("worker", properties)
        .withPropertyValues(
            "okei.notifications.integration-sink.host=mailbox.example.com",
            "okei.notifications.integration-sink.port=2525");
  }

  private static ApplicationContextRunner local(String profiles, String environment) {
    return context(
        profiles,
        "okei.environment=" + environment,
        "spring.mail.host=127.0.0.1",
        "spring.mail.port=9");
  }

  // Sinks do ambiente local

  @ParameterizedTest(name = "perfil {0}, okei.environment={1}")
  @CsvSource({"local, local", "test, test", "local, test", "test, local"})
  void localSinksExistInTheLocalMode(String profile, String environment) {
    local("worker," + profile, environment)
        .run(started -> {
          assertThat(started).hasNotFailed();
          assertThat(started.getBeansOfType(NotificationPort.class).values())
              .hasExactlyElementsOfTypes(LocalEmailSink.class, LocalSmsSink.class);
        });
  }

  @ParameterizedTest
  @ValueSource(strings = {"local", "api,local", "seal,local", "validator,local"})
  void localSinksExistOnlyInTheWorker(String profiles) {
    local(profiles, "local")
        .run(started -> {
          assertThat(started).hasNotFailed();
          assertThat(started).doesNotHaveBean(NotificationPort.class);
        });
  }

  @ParameterizedTest
  @ValueSource(strings = {"production", "staging", "integration"})
  void localSinksDoNotExistOutsideTheLocalProfiles(String environment) {
    local("worker", environment)
        .run(started -> {
          assertThat(started).hasNotFailed();
          assertThat(started).doesNotHaveBean(NotificationPort.class);
        });
  }

  /** A anotação, e não só o perfil: o sink registrado à mão fora do modo local é recusado. */
  @ParameterizedTest(name = "{0} em okei.environment={1}")
  @CsvSource({
    "EMAIL, production",
    "SMS, production",
    "EMAIL, staging",
    "SMS, staging",
    "EMAIL, integration",
    "SMS, integration"
  })
  void localSinkOutsideTheLocalModeRefusesToStart(NotificationChannel channel, String environment) {
    context("worker", "okei.environment=" + environment)
        .withInitializer(started ->
            ((GenericApplicationContext) started)
                .registerBeanDefinition(
                    "stray", new RootBeanDefinition(Sinks.local(channel, 9).getClass())))
        .run(started ->
            assertThat(started.getStartupFailure())
                .hasMessageContaining("local adapters [stray] are loaded outside"));
  }

  // Sink do ambiente de integração

  @Test
  void integrationSinkStartsInTheIntegrationEnvironmentOutsideTheLocalMode() {
    integration(ENABLED, "okei.environment=integration")
        .run(started -> {
          assertThat(started).hasNotFailed();
          assertThat(started.getBeansOfType(NotificationPort.class).values())
              .hasSize(2)
              .allSatisfy(port -> {
                assertThat(port).isExactlyInstanceOf(IntegrationSink.class);
                assertThat(port.provider()).isEqualTo(NotificationProvider.INTEGRATION_SINK);
              })
              .extracting(NotificationPort::channel)
              .containsExactlyInAnyOrder(NotificationChannel.EMAIL, NotificationChannel.SMS);
          assertThat(IntegrationSink.class.isAnnotationPresent(LocalAdapter.class)).isFalse();
          assertThat(LocalEnvironmentGuard.isLocalMode(started.getEnvironment())).isFalse();
        });
  }

  @ParameterizedTest
  @ValueSource(strings = {"production", "staging"})
  void integrationSinkIsRefusedInAnyOtherEnvironmentWithoutTheValue(String environment) {
    integration(ENABLED)
        .withSystemProperties("okei.environment=" + environment)
        .run(started ->
            assertThat(started.getStartupFailure())
                .hasMessage(REFUSED_SINK)
                .hasMessageNotContaining("'" + environment + "'"));
  }

  @Test
  void integrationSinkIsRefusedWithoutTheEnvironment() {
    new ApplicationContextRunner()
        .withPropertyValues("spring.profiles.active=worker", ENABLED)
        .withConfiguration(AutoConfigurations.of(NotificationsAutoConfiguration.class))
        .run(started -> assertThat(started.getStartupFailure()).hasMessage(REFUSED_SINK));
  }

  /** Nos ambientes locais a propriedade é aceita, e quem sobe é o sink local. */
  @ParameterizedTest
  @ValueSource(strings = {"local", "test"})
  void inTheLocalModeOnlyTheLocalSinksStart(String environment) {
    local("worker," + environment, environment)
        .withPropertyValues(ENABLED)
        .run(started -> {
          assertThat(started).hasNotFailed();
          assertThat(started.getBeansOfType(NotificationPort.class).values())
              .hasExactlyElementsOfTypes(LocalEmailSink.class, LocalSmsSink.class);
        });
  }

  @Test
  void withoutThePropertyTheIntegrationEnvironmentHasNoSink() {
    integration("okei.environment=integration")
        .run(started -> {
          assertThat(started).hasNotFailed();
          assertThat(started).doesNotHaveBean(NotificationPort.class);
        });
  }

  @ParameterizedTest
  @ValueSource(strings = {"api", "seal", "validator"})
  void integrationSinkExistsOnlyInTheWorker(String role) {
    integration(ENABLED, "okei.environment=integration", "spring.profiles.active=" + role)
        .run(started -> {
          assertThat(started).hasNotFailed();
          assertThat(started).doesNotHaveBean(NotificationPort.class);
        });
  }

  @ParameterizedTest
  @ValueSource(strings = {"local", "test"})
  void theIntegrationValueDoesNotTurnTheLocalModeOn(String profile) {
    context("worker," + profile, "okei.environment=integration")
        .run(started ->
            assertThat(started.getStartupFailure())
                .hasMessageContaining("but local profiles [" + profile + "] are active"));
  }

  @Test
  void unreadablePropertyIsRefusedWithoutTheValue() {
    integration("okei.environment=integration", ENABLED.replace("true", "canary"))
        .run(started ->
            assertThat(started.getStartupFailure())
                .hasStackTraceContaining(
                    "okei.notifications.integration-sink.enabled must be true or false")
                .satisfies(failure ->
                    assertThat(failure.toString() + failure.getCause()).doesNotContain("canary")));
  }

  @Test
  void integrationSinkWithoutTheServerIsRefusedWithThePropertyNamed() {
    context("worker", ENABLED, "okei.environment=integration")
        .run(started ->
            assertThat(started.getStartupFailure())
                .hasRootCauseMessage(
                    "Refusing to start: configure okei.notifications.integration-sink.host"));
    context(
            "worker",
            ENABLED,
            "okei.environment=integration",
            "okei.notifications.integration-sink.host=mailbox.example.com",
            "okei.notifications.integration-sink.port=canary")
        .run(started ->
            assertThat(started.getStartupFailure())
                .hasRootCauseMessage(
                    "Refusing to start: okei.notifications.integration-sink.port must be a port"
                        + " from 1 to 65535"));
  }

  // Provedor real

  /** Duplo de adaptador de provedor. Não chama ninguém. */
  abstract static class ProviderDouble implements NotificationPort {

    @Override
    public NotificationChannel channel() {
      return NotificationChannel.EMAIL;
    }

    @Override
    public NotificationProvider provider() {
      throw new AssertionError("not called");
    }

    @Override
    public Duration deadline() {
      return Duration.ofSeconds(1);
    }

    @Override
    public Accepted send(NotificationRequest request) {
      throw new AssertionError("not called");
    }
  }

  @ProviderAdapter
  static final class FakeProvider extends ProviderDouble {}

  static final class UnmarkedProvider extends ProviderDouble {}

  /** O método devolve a interface: antes de o bean existir, a anotação não aparece. */
  @Configuration(proxyBeanMethods = false)
  static class MarkedBehindTheInterface {

    @Bean
    NotificationPort hidden() {
      return new FakeProvider();
    }
  }

  @Configuration(proxyBeanMethods = false)
  static class UnmarkedBehindTheInterface {

    @Bean
    NotificationPort hidden() {
      return new UnmarkedProvider();
    }
  }

  @Configuration(proxyBeanMethods = false)
  static class BehindAFactory {

    @Bean
    FactoryBean<NotificationPort> hidden() {
      return new FactoryBean<>() {
        @Override
        public NotificationPort getObject() {
          return new FakeProvider();
        }

        @Override
        public Class<?> getObjectType() {
          return NotificationPort.class;
        }
      };
    }
  }

  /** Quem usa a porta, como o tratador do envio. O produto da fábrica só nasce quando pedido. */
  record PortUser(NotificationPort port) {}

  @ParameterizedTest(name = "{2}, perfis {0}, okei.environment={1}")
  @CsvSource({
    "worker, integration, MarkedBehindTheInterface",
    "worker, integration, UnmarkedBehindTheInterface",
    "worker, integration, BehindAFactory",
    "'worker,local', local, MarkedBehindTheInterface",
    "'worker,local', local, UnmarkedBehindTheInterface",
    "'worker,local', local, BehindAFactory",
    "'worker,test', test, MarkedBehindTheInterface",
    "'worker,test', test, UnmarkedBehindTheInterface",
    "'worker,test', test, BehindAFactory"
  })
  void portThatIsNotASinkIsRefusedByItsClass(
      String profiles, String environment, String configuration) {
    context(profiles, "okei.environment=" + environment)
        .withUserConfiguration(configuration(configuration))
        .withBean(PortUser.class)
        .run(started ->
            assertThat(started.getStartupFailure())
                .hasRootCauseMessage(
                    "Refusing to start: notification port [hidden] is not a sink, and only the"
                        + " sinks are accepted when okei.environment is integration, local or"
                        + " test."));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {"MarkedBehindTheInterface", "UnmarkedBehindTheInterface", "BehindAFactory"})
  void portThatIsNotASinkIsAcceptedInProduction(String configuration) {
    context("worker", "okei.environment=production")
        .withUserConfiguration(configuration(configuration))
        .withBean(PortUser.class)
        .run(started -> {
          assertThat(started).hasNotFailed();
          assertThat(started.getBean(PortUser.class).port()).isInstanceOf(ProviderDouble.class);
        });
  }

  private static Class<?> configuration(String name) {
    return switch (name) {
      case "MarkedBehindTheInterface" -> MarkedBehindTheInterface.class;
      case "UnmarkedBehindTheInterface" -> UnmarkedBehindTheInterface.class;
      case "BehindAFactory" -> BehindAFactory.class;
      default -> throw new IllegalArgumentException(name);
    };
  }

  @ParameterizedTest(name = "perfis {0}, okei.environment={1}")
  @CsvSource({"worker, integration", "'worker,local', local", "'worker,test', test"})
  void providerAdapterIsRefusedWhereOnlyTheSinkIsAccepted(String profiles, String environment) {
    context(profiles, "okei.environment=" + environment)
        .withBean("fakeProvider", FakeProvider.class)
        .run(started ->
            assertThat(started.getStartupFailure())
                .hasMessage(
                    "Refusing to start: notification provider adapters [fakeProvider] are not"
                        + " accepted when okei.environment is integration, local or test. Messages"
                        + " go only to the sink there."));
  }

  @ParameterizedTest
  @ValueSource(strings = {"production", "staging"})
  void providerAdapterIsAcceptedInTheOtherEnvironments(String environment) {
    context("worker", "okei.environment=" + environment)
        .withBean("fakeProvider", FakeProvider.class)
        .run(started -> {
          assertThat(started).hasNotFailed();
          assertThat(started).hasSingleBean(NotificationPort.class);
        });
  }

  /**
   * Com um nome parecido com {@code integration}, nem o provedor nem o sink sobem. A guarda do
   * módulo recusa sozinha, sem depender da guarda global.
   */
  @ParameterizedTest(name = "okei.environment=''{0}'', {1}")
  @CsvSource({
    "INTEGRATION, MarkedBehindTheInterface",
    "'integration ', MarkedBehindTheInterface",
    "' integration', UnmarkedBehindTheInterface",
    "' integration ', MarkedBehindTheInterface",
    "'integration\\n', MarkedBehindTheInterface",
    "Local, MarkedBehindTheInterface",
    "integration-2, UnmarkedBehindTheInterface",
    "Local, BehindAFactory",
    "sandbox, BehindAFactory"
  })
  void environmentOutsideTheListIsRefusedByTheModuleAlone(String environment, String provider) {
    for (boolean sink : List.of(true, false)) {
      new ApplicationContextRunner()
          // O withPropertyValues tiraria os espaços do valor.
          .withInitializer(started ->
              started
                  .getEnvironment()
                  .getPropertySources()
                  .addFirst(
                      new MapPropertySource(
                          "deployment",
                          Map.of(
                              "okei.environment",
                              environment,
                              "okei.notifications.integration-sink.enabled",
                              Boolean.toString(sink)))))
          .withConfiguration(AutoConfigurations.of(NotificationsAutoConfiguration.class))
          .withUserConfiguration(configuration(provider))
          .run(started ->
              assertThat(started.getStartupFailure())
                  .hasMessageStartingWith("Refusing to start: okei.environment must be exactly one")
                  .hasMessageNotContaining("'"));
    }
  }

  // Aplicação inteira

  @Test
  void theApplicationRefusesTheIntegrationSinkInProductionInEveryRole() {
    SpringApplicationBuilder application = application();

    assertThatThrownBy(() -> application.run("--okei.environment=production", "--" + ENABLED))
        .hasMessage(REFUSED_SINK);
  }

  @Test
  void theApplicationStartsInTheIntegrationEnvironment() {
    try (ConfigurableApplicationContext started =
        application().run("--okei.environment=integration", "--" + ENABLED)) {
      assertThat(LocalEnvironmentGuard.isLocalMode(started.getEnvironment())).isFalse();
      assertThat(started.getBeanNamesForType(NotificationPort.class)).isEmpty();
    }
  }

  private static SpringApplicationBuilder application() {
    return new SpringApplicationBuilder(OkeiApplication.class)
        .web(WebApplicationType.NONE)
        .properties(TestPdfGate.properties())
        .profiles("validator");
  }
}
