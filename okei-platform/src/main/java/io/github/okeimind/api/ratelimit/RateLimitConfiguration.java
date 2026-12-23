package io.github.okeimind.api.ratelimit;

import io.github.okeimind.api.HmacKeys;
import io.github.okeimind.api.internal.ratelimit.BucketStateRepository;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import javax.sql.DataSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;

/**
 * Monta o {@link CredentialRateLimiter}, só no perfil {@code api}, o único que registra a {@code
 * /v1}. A chave do HMAC do balde vem do {@link HmacKeys} ({@link HmacKeys#BUCKET_KEY}), com a
 * recusa de subida fora do modo local. O estado fica no banco da aplicação; sem banco não há
 * autenticador de produção, e o limitador fica sem armazenamento.
 */
@Configuration(proxyBeanMethods = false)
@Profile("api")
@EnableConfigurationProperties(RateLimitProperties.class)
public class RateLimitConfiguration {

  @Bean
  CredentialRateLimiter credentialRateLimiter(
      Environment environment,
      RateLimitProperties properties,
      ObjectProvider<DataSource> dataSource,
      ObjectProvider<MeterRegistry> registry,
      Clock clock) {
    BucketKeys keys = new BucketKeys(HmacKeys.resolve(environment, HmacKeys.BUCKET_KEY));
    MeterRegistry meters = registry.getIfAvailable(SimpleMeterRegistry::new);
    DataSource database = dataSource.getIfUnique();
    BucketStateRepository store =
        database == null
            ? null
            : BucketStateRepository.postgres(database, clock, properties.storeTimeout());
    return new CredentialRateLimiter(
        keys,
        new RateLimitPolicyResolver(RateLimitPolicySource.DEFAULT, meters),
        store,
        new StoreGuard(properties.storeTimeout(), meters));
  }
}
