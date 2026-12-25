package io.github.okeimind.shared.outbound;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.shared.SharedConfiguration;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.EnumerablePropertySource;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.core.io.FileSystemResource;
import org.springframework.util.unit.DataSize;

/** Valores padrão, papéis com cliente de saída e a liberação do loopback só no modo local. */
class OutboundConfigTest {

  private static final String LOOPBACK = "okei.outbound.allow-loopback";

  private static ApplicationContextRunner runner(String environment, String... profiles) {
    return new ApplicationContextRunner()
        .withUserConfiguration(SharedConfiguration.class)
        .withConfiguration(AutoConfigurations.of(OutboundAutoConfiguration.class))
        .withBean(MeterRegistry.class, SimpleMeterRegistry::new)
        .withInitializer(context -> context.getEnvironment().setActiveProfiles(profiles))
        .withPropertyValues("okei.environment=" + environment);
  }

  private static Throwable rootOf(Throwable failure) {
    Throwable root = failure;
    while (root.getCause() != null) {
      root = root.getCause();
    }
    return root;
  }

  private static OutboundProperties bind(Map<String, String> values) {
    return new Binder(new MapConfigurationPropertySource(values))
        .bindOrCreate("okei.outbound", OutboundProperties.class);
  }

  @Test
  void defaultsAreTheDocumentedOnes() {
    OutboundProperties defaults = bind(Map.of());
    assertThat(defaults.attemptTimeout()).isEqualTo(Duration.ofSeconds(10));
    assertThat(defaults.connectTimeout()).isEqualTo(Duration.ofSeconds(3));
    assertThat(defaults.maxLookups()).isEqualTo(32);
    assertThat(defaults.maxConnections()).isEqualTo(128);
    assertThat(defaults.maxResponseSize()).isEqualTo(DataSize.ofBytes(65536));
    assertThat(defaults.maxHeaderSize()).isEqualTo(DataSize.ofBytes(16384));
    assertThat(defaults.maxHeaders()).isEqualTo(100);
    assertThat(defaults.maxUrlLength()).isEqualTo(2048);
    assertThat(defaults.ports()).isEqualTo(Set.of(443));
    assertThat(defaults.allowLoopback()).isFalse();
  }

  @ParameterizedTest
  @CsvSource({
    "attempt-timeout, 0s",
    "attempt-timeout, -1s",
    "attempt-timeout, 999us",
    "connect-timeout, 0s",
    "connect-timeout, 999us",
    "max-lookups, 0",
    "max-connections, 1",
    "max-response-size, 0B",
    "max-response-size, 3GB",
    "max-header-size, 0B",
    "max-headers, 0"
  })
  void limitThatTurnsAControlOffIsRefused(String name, String value) {
    assertThatThrownBy(() -> bind(Map.of("okei.outbound." + name, value)))
        .rootCause()
        .hasMessageContaining("okei.outbound." + name);
  }

  @Test
  void timeoutOfOneMillisecondIsAccepted() {
    OutboundProperties shortest =
        bind(
            Map.of("okei.outbound.attempt-timeout", "1ms", "okei.outbound.connect-timeout", "1ms"));
    assertThat(shortest.attemptTimeout()).isEqualTo(Duration.ofMillis(1));
    assertThat(shortest.connectTimeout()).isEqualTo(Duration.ofMillis(1));
  }

  /** Um prazo que não cabe em nanossegundos subiria e falharia em cada envio. */
  @ParameterizedTest
  @ValueSource(strings = {"attempt-timeout", "connect-timeout"})
  void timeoutTooLongToCountRefusesTheStartAlsoInTheLocalMode(String name) {
    String property = "okei.outbound." + name;
    runner("test", "worker", "test")
        .withPropertyValues(property + "=1d")
        .run(context -> assertThat(context).hasNotFailed());
    for (String value : List.of("86400001ms", "110000d", "PT2562047788015215H")) {
      runner("test", "worker", "test")
          .withPropertyValues(property + "=" + value)
          .run(context -> {
            assertThat(context).hasFailed();
            assertThat(rootOf(context.getStartupFailure()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage(property + " must be at most 1 day");
          });
    }
  }

  /** O teto exato sobe; um passo acima não, em nenhum papel com saída. */
  @ParameterizedTest
  @CsvSource({
    "attempt-timeout, 10s, 10001ms, 10s",
    "connect-timeout, 10s, 10001ms, 10s",
    "max-lookups, 64, 65, 64",
    "max-connections, 256, 257, 256"
  })
  void valueAboveTheCeilingRefusesTheStartOutsideTheLocalMode(
      String name, String ceiling, String above, String text) {
    String property = "okei.outbound." + name;
    for (String profile : List.of("worker", "seal")) {
      runner("production", profile)
          .withPropertyValues(property + "=" + ceiling)
          .run(context -> assertThat(context).hasNotFailed());
      runner("production", profile)
          .withPropertyValues(property + "=" + above)
          .run(context -> {
            assertThat(context).hasFailed();
            assertThat(rootOf(context.getStartupFailure()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage(
                    "Refusing to start: "
                        + property
                        + " must be at most "
                        + text
                        + " outside the local mode");
          });
    }
    runner("test", "worker", "test")
        .withPropertyValues(property + "=" + above)
        .run(context -> assertThat(context).hasNotFailed());
  }

  @ParameterizedTest
  @ValueSource(strings = {"0", "65536", "-1"})
  void portListOutsideTheTcpRangeIsRefused(String port) {
    assertThatThrownBy(() -> bind(Map.of("okei.outbound.ports", port)).rules(false))
        .isInstanceOf(RuntimeException.class);
  }

  @Test
  void releasedLoopbackNeedsTheLocalModeAlsoInTheRules() {
    OutboundProperties released = bind(Map.of(LOOPBACK, "true"));
    assertThatThrownBy(() -> released.rules(false)).isInstanceOf(IllegalStateException.class);
    assertThat(released.rules(true).loopback()).isTrue();
    assertThatIllegalArgumentException()
        .isThrownBy(() ->
            new OutboundPost(
                TestOutbound.outsideLocalMode().build().read("https://hooks.example.com/"),
                "application/json",
                Map.of("Host", "x"),
                new byte[0]));
  }

  // Papéis

  @ParameterizedTest
  @CsvSource({"worker, 1, 1", "seal, 1, 0", "api, 0, 0", "validator, 0, 0"})
  void clientAndNameLookupExistOnlyInTheRolesWithEgress(
      String profile, int clients, int webhookClients) {
    runner("production", profile)
        .run(context -> {
          assertThat(context).hasNotFailed();
          assertThat(context.getBeansOfType(OutboundClients.class)).hasSize(clients);
          assertThat(context.getBeansOfType(HostLookup.class)).hasSize(clients);
          assertThat(context.getBeansOfType(OutboundProperties.class)).hasSize(clients);
          assertThat(context.getBeansOfType(OutboundHttp.class)).hasSize(webhookClients);
        });
  }

  // Liberação do loopback

  @ParameterizedTest(name = "perfil {0}, {1}")
  @CsvSource({
    "worker, production, true",
    "api, production, true",
    "seal, production, true",
    "validator, production, true",
    "worker, staging, true",
    "worker, production, TRUE",
    "worker, production, on",
    "worker, production, yes",
    "worker, production, 1",
    "worker, production, canario"
  })
  void releasedLoopbackOutsideTheLocalModeRefusesTheStart(
      String profile, String environment, String value) {
    runner(environment, profile)
        .withPropertyValues(LOOPBACK + "=" + value)
        .run(context -> {
          assertThat(context).hasFailed();
          assertThat(rootOf(context.getStartupFailure()))
              .isInstanceOf(IllegalStateException.class)
              .hasMessageStartingWith("Refusing to start: " + LOOPBACK)
              .hasMessageNotContaining("canario");
        });
  }

  /** As duas formas de variável de ambiente que chegam à propriedade. */
  @ParameterizedTest
  @ValueSource(strings = {"OKEI_OUTBOUND_ALLOWLOOPBACK", "OKEI_OUTBOUND_ALLOW_LOOPBACK"})
  void environmentVariableDoesNotReleaseTheLoopbackOutsideTheLocalMode(String variable) {
    for (String profile : List.of("worker", "api", "seal", "validator")) {
      runner("production", profile)
          .withInitializer(context ->
              context
                  .getEnvironment()
                  .getPropertySources()
                  .addFirst(
                      new SystemEnvironmentPropertySource(
                          "test-systemEnvironment", Map.of(variable, "true"))))
          .run(context -> {
            if (context.getStartupFailure() != null) {
              assertThat(rootOf(context.getStartupFailure())).hasMessageContaining(LOOPBACK);
              return;
            }
            // Só é aceitável subir se a forma da variável não chega à propriedade.
            assertThat(variable).isEqualTo("OKEI_OUTBOUND_ALLOW_LOOPBACK");
            assertThat(Binder.get(context.getEnvironment()).bind(LOOPBACK, String.class).isBound())
                .isFalse();
            context
                .getBeansOfType(OutboundClients.class)
                .values()
                .forEach(clients -> assertThat(clients.rules().loopback()).isFalse());
          });
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "false", "FALSE"})
  void propertyOffStartsOutsideTheLocalMode(String value) {
    ApplicationContextRunner runner = runner("production", "worker");
    (value.isEmpty() ? runner : runner.withPropertyValues(LOOPBACK + "=" + value))
        .run(context -> {
          assertThat(context).hasNotFailed();
          assertThat(context.getBean(OutboundClients.class).rules().loopback()).isFalse();
        });
  }

  @Test
  void localModeAcceptsTheLoopbackOnlyWithTheProperty() {
    runner("test", "worker", "test")
        .run(context -> {
          OutboundClients clients = context.getBean(OutboundClients.class);
          assertThatThrownBy(() -> clients.read("http://localhost:18080/"))
              .isInstanceOf(RefusedUrlException.class);
          assertThatThrownBy(() -> clients.read("https://127.0.0.1:18080/"))
              .isInstanceOf(RefusedUrlException.class);
        });
    runner("test", "worker", "test")
        .withPropertyValues(LOOPBACK + "=true")
        .run(context -> {
          OutboundClients clients = context.getBean(OutboundClients.class);
          assertThat(clients.check(clients.read("http://localhost:18080/"))).isEmpty();
          assertThat(clients.check(clients.read("http://[::1]:18080/"))).isEmpty();
          // Outra faixa interna continua recusada
          assertThatThrownBy(() -> clients.read("http://10.0.0.5/"))
              .isInstanceOf(RefusedUrlException.class);
        });
  }

  /** Nenhum arquivo de configuração do artefato define a propriedade, nem desligada. */
  @Test
  void noApplicationFileDefinesTheLoopbackProperty() throws IOException {
    Path resources =
        Path.of(System.getProperty("basedir", System.getProperty("user.dir")))
            .resolve("src/main/resources");
    List<String> read = new ArrayList<>();
    try (Stream<Path> files = Files.walk(resources)) {
      for (Path file :
          files
              .filter(Files::isRegularFile)
              .filter(path -> path.getFileName().toString().matches(".*\\.(ya?ml|properties)"))
              .toList()) {
        String name = file.getFileName().toString();
        read.add(name);
        String compact = Files.readString(file).toLowerCase(java.util.Locale.ROOT);
        assertThat(compact.replaceAll("[^a-z]", "")).as(name).doesNotContain("allowloopback");
        if (name.endsWith("yml")) {
          for (PropertySource<?> source :
              new YamlPropertySourceLoader().load(name, new FileSystemResource(file))) {
            assertThat(((EnumerablePropertySource<?>) source).getPropertyNames())
                .as(name)
                .noneMatch(property -> property.contains("loopback"));
          }
        }
      }
    }
    assertThat(read).contains("application.yml", "application-local.yml");
  }
}
