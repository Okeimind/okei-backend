package io.github.okeimind.shared.adapters.tsa;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.shared.SharedConfiguration;
import io.github.okeimind.shared.TimestampEnvironment;
import io.github.okeimind.shared.TimestampPort;
import io.github.okeimind.shared.TimestampResult;
import io.github.okeimind.shared.outbound.OutboundAutoConfiguration;
import io.github.okeimind.testing.LocalPorts;
import io.github.okeimind.testing.LocalPorts.Port;
import io.github.okeimind.testing.LocalProjectOwnership;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/**
 * A TSA do Compose pelo cliente de saída único, nos beans dos perfis {@code worker} e {@code seal}
 * em modo local. Sem o Compose, o teste é pulado com aviso; com {@code -Dokei.local.required=true},
 * falha.
 */
class TsaOutboundIT {

  private static final Path ROOT =
      Path.of(System.getProperty("basedir", System.getProperty("user.dir")))
          .toAbsolutePath()
          .getParent();
  private static final LocalPorts PORTS = LocalPorts.of(ROOT);

  @BeforeAll
  static void requireTheComposeEnvironment() {
    LocalProjectOwnership.requireComposeEnvironment(
        "TsaOutboundIT", ROOT, PORTS, List.of(Port.TSA), List.of("pki/root.crt"), true);
  }

  private static ApplicationContextRunner application(String profile) {
    String url = PORTS.localhostUrl(Port.TSA) + "/tsa";
    String anchor = ROOT.resolve(".okei-local/pki/root.crt").toUri().toString();
    return new ApplicationContextRunner()
        .withUserConfiguration(SharedConfiguration.class)
        .withConfiguration(
            AutoConfigurations.of(OutboundAutoConfiguration.class, TsaAutoConfiguration.class))
        .withBean(MeterRegistry.class, SimpleMeterRegistry::new)
        .withInitializer(context -> context.getEnvironment().setActiveProfiles("local", profile))
        .withPropertyValues(
            "okei.environment=local",
            "okei.tsa.production.url=" + url,
            "okei.tsa.production.trust-anchors=" + anchor,
            "okei.tsa.sandbox.url=" + url,
            "okei.tsa.sandbox.trust-anchors=" + anchor);
  }

  @ParameterizedTest
  @ValueSource(strings = {"worker", "seal"})
  void theComposeTsaAnswersThroughTheSingleClient(String profile) throws Exception {
    byte[] digest =
        MessageDigest.getInstance("SHA-256")
            .digest("cliente de saída único".getBytes(StandardCharsets.UTF_8));
    application(profile)
        .withPropertyValues("okei.outbound.allow-loopback=true")
        .run(context -> {
          TimestampPort port = context.getBean(TimestampPort.class);
          Clock clock = context.getBean(Clock.class);
          for (TimestampEnvironment environment : TimestampEnvironment.values()) {
            TimestampResult result = port.timestamp(environment, "SHA-256", digest);
            assertThat(result.environment()).isEqualTo(environment);
            assertThat(result.digest()).isEqualTo(digest);
            assertThat(Duration.between(clock.instant(), result.genTime()).abs())
                .isLessThan(Duration.ofMinutes(5));
          }
        });
  }

  @ParameterizedTest
  @ValueSource(strings = {"worker", "seal"})
  void withoutTheReleaseTheComposeTsaIsRefusedAtTheStart(String profile) {
    application(profile)
        .run(context ->
            assertThat(context)
                .getFailure()
                .rootCause()
                .hasMessageContaining("okei.outbound.allow-loopback"));
  }
}
