package io.github.okeimind.shared.adapters.tsa;

import io.github.okeimind.shared.outbound.OutboundAutoConfiguration;
import io.github.okeimind.shared.outbound.OutboundClients;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Profile;

/**
 * Liga a {@code TimestampPort} só nos perfis {@code worker} (âncora) e {@code seal} (selo). Nos
 * perfis {@code api} e {@code validator} não há bean da porta nem leitura de {@code okei.tsa.*}.
 *
 * <p>A URL e os endereços passam pela guarda da saída ({@link OutboundClients}), a mesma dos
 * webhooks. O loopback só é aceito no modo local com {@code okei.outbound.allow-loopback} ligada.
 * Fora do modo local, a aplicação não sobe sem ao menos um ambiente configurado nem com URL que não
 * seja {@code https} pública. No {@code worker} há também a conferência do carimbo guardado ({@link
 * StoredTimestampVerifier}), com as mesmas âncoras.
 */
@AutoConfiguration(after = OutboundAutoConfiguration.class)
@Profile({"worker", "seal"})
@EnableConfigurationProperties(TsaProperties.class)
public class TsaAutoConfiguration {

  @Bean
  TsaTimestampAdapter timestampPort(
      TsaProperties properties,
      Clock clock,
      MeterRegistry meterRegistry,
      OutboundClients outboundClients) {
    return TsaTimestampAdapter.create(properties, clock, meterRegistry, outboundClients);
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
