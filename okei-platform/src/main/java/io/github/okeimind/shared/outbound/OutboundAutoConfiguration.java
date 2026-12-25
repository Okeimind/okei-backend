package io.github.okeimind.shared.outbound;

import io.github.okeimind.shared.LocalEnvironmentGuard;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;

/**
 * Liga a saída HTTP só nos papéis com egress: {@code worker} (webhooks e TSA) e {@code seal} (TSA).
 * Nos papéis {@code api} e {@code validator} não há bean de cliente nem de consulta de nomes. O
 * cliente dos webhooks existe só no {@code worker}; o da TSA é do adaptador dela.
 */
@AutoConfiguration
@Profile({"worker", "seal"})
@EnableConfigurationProperties(OutboundProperties.class)
public class OutboundAutoConfiguration {

  @Bean
  @ConditionalOnMissingBean
  HostLookup hostLookup() {
    return HostLookup.system();
  }

  @Bean
  OutboundClients outboundClients(
      OutboundProperties properties,
      HostLookup lookup,
      MeterRegistry meterRegistry,
      Environment environment) {
    return new OutboundClients(
        properties, LocalEnvironmentGuard.isLocalMode(environment), lookup, meterRegistry);
  }

  @Bean
  @Profile("worker")
  OutboundHttp webhookHttp(OutboundClients clients) {
    return clients.webhook();
  }
}
