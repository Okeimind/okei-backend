package io.github.okeimind.shared.adapters.worm;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.shared.SharedConfiguration;
import io.github.okeimind.shared.TestEnvironments;
import io.github.okeimind.shared.WormEnvironment;
import io.github.okeimind.shared.WormPort;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/**
 * Ligação do adaptador da WORM do provedor: perfis, propriedades obrigatórias e o bucket de cada
 * ambiente. A lista de propriedades fica fixa aqui, com os nomes do guia.
 */
class S3WormAutoConfigurationTest {

  private static final String PREFIX = "okei.worm.provider.";

  private SimulatedWorm worm;

  @BeforeEach
  void start() {
    worm = SimulatedWorm.start(Clock.fixed(Instant.parse("2026-12-19T10:00:00Z"), ZoneOffset.UTC));
  }

  @AfterEach
  void stop() {
    worm.close();
  }

  private static ApplicationContextRunner runner(String... profiles) {
    return new ApplicationContextRunner()
        .withUserConfiguration(SharedConfiguration.class)
        .withConfiguration(
            AutoConfigurations.of(LocalWormAutoConfiguration.class, S3WormAutoConfiguration.class))
        .withInitializer(context -> context.getEnvironment().setActiveProfiles(profiles));
  }

  private ApplicationContextRunner outsideTheLocalMode(String profile) {
    return runner(profile)
        .withPropertyValues(TestEnvironments.OUTSIDE_LOCAL_MODE)
        .withPropertyValues(worm.properties());
  }

  private String[] propertiesWithout(String name) {
    List<String> kept = new ArrayList<>();
    for (String property : worm.properties()) {
      if (!property.startsWith(PREFIX + name + "=")) {
        kept.add(property);
      }
    }
    assertThat(kept).hasSize(worm.properties().length - 1);
    return kept.toArray(String[]::new);
  }

  @ParameterizedTest
  @ValueSource(strings = {"api", "worker", "seal"})
  void theRolesThatUseThePortGetTheProviderAdapter(String profile) {
    outsideTheLocalMode(profile)
        .run(context -> {
          assertThat(context).hasNotFailed().hasSingleBean(WormPort.class);
          assertThat(context.getBean(WormPort.class)).isInstanceOf(S3WormAdapter.class);
        });
    assertThat(worm.server.connections()).as("nothing is requested at start").isZero();
  }

  @ParameterizedTest
  @ValueSource(strings = {"validator", "default"})
  void theOtherProfilesHaveNoAdapter(String profile) {
    outsideTheLocalMode(profile)
        .run(context -> assertThat(context).hasNotFailed().doesNotHaveBean(WormPort.class));
  }

  @ParameterizedTest
  @CsvSource({"test, okei.environment=test", "local, okei.environment=local"})
  void inTheLocalModeOnlyTheLocalAdapterExists(
      String profile, String environment, @TempDir Path directory) {
    runner("worker", profile)
        .withPropertyValues(environment, LocalWormAutoConfiguration.PROPERTY + "=" + directory)
        .withPropertyValues(worm.properties())
        .run(context -> {
          assertThat(context).hasNotFailed().hasSingleBean(WormPort.class);
          assertThat(context.getBean(WormPort.class)).isInstanceOf(LocalWormAdapter.class);
        });
  }

  @Test
  void withoutAnyPropertyThereIsNoAdapterAndNoFailure() {
    runner("api")
        .withPropertyValues(TestEnvironments.OUTSIDE_LOCAL_MODE)
        .run(context -> assertThat(context).hasNotFailed().doesNotHaveBean(WormPort.class));
  }

  /** Sem uma propriedade, ou com ela em branco: a subida é recusada, com o nome e sem valor. */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "endpoint",
        "region",
        "access-key",
        "secret-key",
        "production.bucket",
        "sandbox.bucket",
        "write-mode"
      })
  void anIncompleteConfigurationIsRefusedNamingOnlyTheMissingProperty(String missing) {
    for (String[] properties :
        List.of(propertiesWithout(missing), new String[] {PREFIX + missing + "=  "})) {
      ApplicationContextRunner runner =
          runner("worker")
              .withPropertyValues(TestEnvironments.OUTSIDE_LOCAL_MODE)
              .withPropertyValues(propertiesWithout(missing))
              .withPropertyValues(properties);
      runner.run(context -> {
        assertThat(context).hasFailed();
        String message = rootMessage(context.getStartupFailure());
        assertThat(message)
            .isEqualTo(
                "Refusing to start: the WORM provider configuration is incomplete; configure "
                    + PREFIX
                    + missing);
        assertNoValue(message);
      });
    }
    assertThat(worm.server.connections()).isZero();
  }

  @ParameterizedTest
  @CsvSource({
    "write-mode, both",
    "endpoint, ftp://203.0.113.10",
    "endpoint, not a url",
    "connect-timeout, 0s",
    "read-timeout, 0s",
    "read-timeout, 10ns",
    "read-attempts, 0",
    "read-attempts, 11"
  })
  void anInvalidValueIsRefusedWithoutTheValue(String name, String value) {
    outsideTheLocalMode("worker")
        .withPropertyValues(PREFIX + name + "=" + value)
        .run(context -> {
          assertThat(context).hasFailed();
          String message = rootMessage(context.getStartupFailure());
          assertThat(message).contains(PREFIX + name).doesNotContain("'" + value + "'");
          if (value.length() > 5) {
            assertThat(message).doesNotContain(value);
          }
          assertNoValue(message);
        });
  }

  @Test
  void theSameBucketForTheTwoEnvironmentsIsRefused() {
    outsideTheLocalMode("worker")
        .withPropertyValues(PREFIX + "sandbox.bucket=" + worm.production)
        .run(context -> {
          assertThat(context).hasFailed();
          assertThat(rootMessage(context.getStartupFailure()))
              .contains("must name different buckets")
              .doesNotContain(worm.production);
        });
  }

  @Test
  void theUnconditionalModeSendsNoCondition() {
    outsideTheLocalMode("worker")
        .withPropertyValues(PREFIX + "write-mode=unconditional")
        .run(context -> {
          context.getBean(WormPort.class).putIfAbsent("checkpoints/production/1", new byte[1]);
          // A primeira requisição é a listagem de antes da gravação
          assertThat(worm.server.requests())
              .filteredOn(request -> request.operation().equals("PutObject"))
              .singleElement()
              .satisfies(put -> assertThat(put.headers()).doesNotContainKey("if-none-match"));
        });
  }

  @Test
  void theLockOfEachEnvironmentIsAskedToItsOwnBucket() {
    outsideTheLocalMode("worker")
        .run(context -> {
          WormPort port = context.getBean(WormPort.class);
          port.bucketLock(WormEnvironment.SANDBOX);
          assertThat(worm.server.countOn(worm.sandbox)).isEqualTo(1);
          assertThat(worm.server.countOn(worm.production)).isZero();
          port.bucketLock(WormEnvironment.PRODUCTION);
          assertThat(worm.server.countOn(worm.sandbox)).isEqualTo(1);
          assertThat(worm.server.countOn(worm.production)).isEqualTo(1);
        });
  }

  @Test
  void noConfigurationObjectShowsAValue() {
    outsideTheLocalMode("worker")
        .run(context -> {
          assertNoValue(context.getBean(S3WormProperties.class).toString());
          assertNoValue(context.getBean(S3WormProperties.class).requireComplete().toString());
          assertNoValue(context.getBean(WormPort.class).toString());
        });
  }

  private void assertNoValue(String text) {
    assertThat(text)
        .doesNotContain(
            worm.accessKey,
            worm.secretKey,
            worm.production,
            worm.sandbox,
            worm.server.endpoint().toString());
  }

  private static String rootMessage(Throwable failure) {
    Throwable root = failure;
    while (root.getCause() != null) {
      root = root.getCause();
    }
    return String.valueOf(root.getMessage());
  }
}
