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
 * <p>As guardas de URL e de endereço só ficam desligadas no modo local: perfil {@code local} ou
 * {@code test} ativo e {@code okei.environment} {@code local} ou {@code test}, os dois juntos
 * ({@link LocalEnvironmentGuard#isLocalMode}). Fora dele, a aplicação não sobe sem ao menos um
 * ambiente configurado nem com URL que não seja {@code https} pública. No {@code worker} há também
 * a conferência do carimbo guardado ({@link StoredTimestampVerifier}), com as mesmas âncoras.
 */
@AutoConfiguration
@Profile({"worker", "seal"})
@EnableConfigurationProperties(TsaProperties.class)
public class TsaAutoConfiguration {

  @Bean
  TsaTimestampAdapter timestampPort(
      TsaProperties properties, Clock clock, MeterRegistry meterRegistry, Environment environment) {
    boolean localOrTest = LocalEnvironmentGuard.isLocalMode(environment);
    return TsaTimestampAdapter.create(properties, clock, meterRegistry, localOrTest);
  }

  /**
   * Conferência do carimbo guardado, sem rede, com as âncoras da porta. Só no {@code worker}, que
   * roda a conferência diária da âncora.
   */
  @Bean
  @Profile("worker")
  StoredTimestampVerifier storedTimestampVerifier(TsaTimestampAdapter timestampPort) {
    return StoredTimestampVerifier.of(timestampPort);
  }
}
