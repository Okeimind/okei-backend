package io.github.okeimind.api.ratelimit;

import com.zaxxer.hikari.HikariDataSource;
import io.github.okeimind.api.HmacKeys;
import io.github.okeimind.api.internal.ratelimit.BucketStateRepository;
import io.github.okeimind.api.internal.ratelimit.BucketStateRepository.ClockTimeMeter;
import io.github.okeimind.api.internal.ratelimit.KeyCoalescer;
import io.github.okeimind.api.internal.ratelimit.LimiterDataSource;
import io.github.okeimind.api.internal.ratelimit.LocalBuckets;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import javax.sql.DataSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.jdbc.autoconfigure.DataSourceProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;

/**
 * Monta o {@link CredentialRateLimiter}, só no perfil {@code api}, o único que registra a {@code
 * /v1}. A chave do HMAC do balde vem do {@link HmacKeys} ({@link HmacKeys#BUCKET_KEY}), com a
 * recusa de subida fora do modo local.
 *
 * <p>O estado fica no banco da aplicação, lido por um pool próprio do limitador ({@link
 * LimiterDataSource}), com a URL, o usuário e a senha de {@code spring.datasource}, e não pelo pool
 * do negócio. Sem banco não há autenticador de produção, e o limitador fica sem armazenamento.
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
      ObjectProvider<DataSourceProperties> dataSourceProperties,
      ObjectProvider<MeterRegistry> registry,
      Clock clock) {
    BucketKeys keys = new BucketKeys(HmacKeys.resolve(environment, HmacKeys.BUCKET_KEY));
    MeterRegistry meters = registry.getIfAvailable(SimpleMeterRegistry::new);
    LocalBuckets local = new LocalBuckets(properties.localMaxKeys(), new ClockTimeMeter(clock));
    RateLimitPolicyResolver policies =
        new RateLimitPolicyResolver(RateLimitPolicySource.DEFAULT, meters);
    RateLimitSignals signals = new RateLimitSignals(meters);
    DataSourceProperties database = dataSourceProperties.getIfAvailable();
    if (dataSource.getIfUnique() == null || database == null) {
      return new CredentialRateLimiter(
          keys, policies, null, local, signals, properties.storeTimeout(), () -> {});
    }
    HikariDataSource pool =
        LimiterDataSource.create(
            database.determineUrl(),
            database.determineUsername(),
            database.determinePassword(),
            properties.poolSize(),
            properties.lockTimeout(),
            properties.statementTimeout());
    KeyCoalescer store =
        new KeyCoalescer(
            BucketStateRepository.postgres(pool, clock, properties.storeTimeout()),
            properties.poolSize(),
            properties.localMaxKeys());
    return new CredentialRateLimiter(
        keys,
        policies,
        store,
        local,
        signals,
        properties.storeTimeout(),
        () -> {
          store.close();
          pool.close();
        });
  }
}
