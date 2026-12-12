package io.github.okeimind.shared.adapters.tsa;

import io.github.okeimind.shared.LocalEnvironmentGuard;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;

/**
 * Liga a {@code TimestampPort} só nos perfis {@code worker} (âncora) e {@code seal} (selo). Nos
 * perfis {@code api} e {@code validator} não há bean da porta nem leitura de {@code okei.tsa.*}.
 *
 * <p>Fora dos ambientes local e de teste ({@code okei.environment}), a aplicação não sobe sem ao
 * menos um ambiente configurado nem com URL que não seja {@code https} pública.
 */
@AutoConfiguration
@Profile({"worker", "seal"})
@EnableConfigurationProperties(TsaProperties.class)
public class TsaAutoConfiguration {

  @Bean
  TsaTimestampAdapter timestampPort(
      TsaProperties properties, Clock clock, MeterRegistry meterRegistry, Environment environment) {
    boolean localOrTest =
        LocalEnvironmentGuard.isLocalEnvironment(
            environment.getProperty(LocalEnvironmentGuard.ENVIRONMENT_PROPERTY));
    return TsaTimestampAdapter.create(properties, clock, meterRegistry, localOrTest);
  }
}
