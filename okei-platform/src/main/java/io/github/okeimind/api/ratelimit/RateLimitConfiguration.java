package io.github.okeimind.api.ratelimit;

import com.zaxxer.hikari.HikariDataSource;
import io.github.okeimind.api.HmacKeys;
import io.github.okeimind.api.internal.ratelimit.BucketStateRepository;
import io.github.okeimind.api.internal.ratelimit.BucketStateRepository.ClockTimeMeter;
import io.github.okeimind.api.internal.ratelimit.KeyCoalescer;
import io.github.okeimind.api.internal.ratelimit.LimiterDataSource;
import io.github.okeimind.api.ratelimit.AddressRateLimitProperties.IpFailures;
import io.github.okeimind.api.ratelimit.AddressRateLimitProperties.KeyIdFailures;
import io.github.okeimind.shared.PoolTimeouts;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.servlet.DispatcherType;
import java.time.Clock;
import javax.sql.DataSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.jdbc.autoconfigure.DataSourceProperties;
import org.springframework.boot.security.autoconfigure.web.servlet.SecurityFilterProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import tools.jackson.databind.json.JsonMapper;

/**
 * Monta os limitadores, só no perfil {@code api}, o único que registra a {@code /v1}. Todas as
 * classes de balde dividem o armazenamento ({@link LimiterStore}); cada uma tem o seu mapa local. A
 * chave do HMAC do balde vem do {@link HmacKeys} ({@link HmacKeys#BUCKET_KEY}), com a recusa de
 * subida fora do modo local.
 *
 * <p>O estado fica no banco da aplicação, lido por um pool próprio do limitador ({@link
 * LimiterDataSource}), com a URL, o usuário e a senha de {@code spring.datasource}, e não pelo pool
 * do negócio. Sem banco não há autenticador de produção, e o limitador fica sem armazenamento.
 */
@Configuration(proxyBeanMethods = false)
@Profile("api")
@EnableConfigurationProperties({RateLimitProperties.class, AddressRateLimitProperties.class})
public class RateLimitConfiguration {

  /** Ordem do filtro das rotas públicas: antes da cadeia do Spring Security. */
  static final int PUBLIC_ROUTES_ORDER = SecurityFilterProperties.DEFAULT_FILTER_ORDER - 10;

  @Bean
  BucketKeys bucketKeys(Environment environment) {
    return new BucketKeys(HmacKeys.resolve(environment, HmacKeys.BUCKET_KEY));
  }

  /** Faixa malformada em {@code okei.ratelimit.trusted-proxies} recusa a subida aqui. */
  @Bean
  ClientIpResolver clientIpResolver(
      AddressRateLimitProperties properties, ObjectProvider<MeterRegistry> registry) {
    return properties.clientIpResolver(registry.getIfAvailable(SimpleMeterRegistry::new));
  }

  @Bean
  LimiterStore limiterStore(
      RateLimitProperties properties,
      ObjectProvider<DataSource> dataSource,
      ObjectProvider<DataSourceProperties> dataSourceProperties,
      Clock clock) {
    DataSourceProperties database = dataSourceProperties.getIfAvailable();
    if (dataSource.getIfUnique() == null || database == null) {
      return new LimiterStore(null, null, properties.storeTimeout(), () -> {});
    }
    HikariDataSource pool =
        LimiterDataSource.create(
            database.determineUrl(),
            database.determineUsername(),
            database.determinePassword(),
            properties.poolSize(),
            properties.poolMinimumIdle(),
            properties.lockTimeout(),
            properties.statementTimeout(),
            new PoolTimeouts(
                properties.connectTimeout(),
                properties.socketTimeout(),
                properties.loginTimeout()));
    KeyCoalescer coalescer =
        new KeyCoalescer(
            BucketStateRepository.postgres(pool, clock, properties.storeTimeout()),
            properties.poolSize(),
            properties.localMaxKeys());
    return new LimiterStore(
        coalescer,
        pool,
        properties.storeTimeout(),
        () -> {
          coalescer.close();
          pool.close();
        });
  }

  @Bean
  ClassLimiters classLimiters(
      LimiterStore store, ObjectProvider<MeterRegistry> registry, Clock clock) {
    RateLimitSignals signals =
        new RateLimitSignals(registry.getIfAvailable(SimpleMeterRegistry::new));
    return new ClassLimiters(store, signals, new ClockTimeMeter(clock));
  }

  @Bean
  CredentialRateLimiter credentialRateLimiter(
      BucketKeys keys,
      ClassLimiters limiters,
      RateLimitProperties properties,
      ObjectProvider<MeterRegistry> registry) {
    return new CredentialRateLimiter(
        keys,
        new RateLimitPolicyResolver(
            RateLimitPolicySource.DEFAULT, registry.getIfAvailable(SimpleMeterRegistry::new)),
        limiters.of(BucketClass.CREDENTIAL, properties.localMaxKeys()));
  }

  @Bean
  PublicRouteRateLimiter publicRouteRateLimiter(
      BucketKeys keys,
      ClientIpResolver addresses,
      LimiterStore store,
      ClassLimiters limiters,
      AddressRateLimitProperties properties,
      Clock clock) {
    return new PublicRouteRateLimiter(
        addresses,
        routeClass -> {
          BucketClass bucketClass = BucketClass.of(routeClass);
          PerMinutePolicy policy = properties.policyOf(routeClass);
          return new AddressLimiter(
              keys,
              bucketClass,
              policy,
              limiters.of(bucketClass, properties.localMaxKeysOf(routeClass)),
              store.newAddressCeilings(properties.maxNewBucketsPerMinuteOf(routeClass), clock),
              limiters.prefixes(
                  keys,
                  bucketClass,
                  policy.times(properties.prefixBucketFactor()),
                  properties.prefixBucketMaxKeysOf(routeClass)));
        });
  }

  @Bean
  AuthFailureLimiter authFailureLimiter(
      BucketKeys keys,
      ClientIpResolver addresses,
      LimiterStore store,
      ClassLimiters limiters,
      AddressRateLimitProperties properties,
      Clock clock) {
    IpFailures perIp = properties.authFailures().perIp();
    KeyIdFailures perKeyId = properties.authFailures().perKeyId();
    PerMinutePolicy ipPolicy = new PerMinutePolicy(perIp.perMinute());
    PerMinutePolicy keyIdPolicy = new PerMinutePolicy(perKeyId.perMinute());
    return new AuthFailureLimiter(
        keys,
        addresses,
        new AddressLimiter(
            keys,
            BucketClass.AUTH_FAILURE_IP,
            ipPolicy,
            limiters.of(BucketClass.AUTH_FAILURE_IP, perIp.localMaxKeys()),
            store.newAddressCeilings(perIp.maxNewBucketsPerMinute(), clock),
            limiters.prefixes(
                keys,
                BucketClass.AUTH_FAILURE_IP,
                ipPolicy.times(properties.prefixBucketFactor()),
                perIp.prefixBucketMaxKeys())),
        limiters.of(
            BucketClass.AUTH_FAILURE_KEY_ID,
            perKeyId.localMaxKeys(),
            store.ceilings(
                keys.classPrefix(BucketClass.AUTH_FAILURE_KEY_ID),
                perKeyId.maxBuckets(),
                perKeyId.maxNewBucketsPerMinute(),
                clock),
            keys.overflow(BucketClass.AUTH_FAILURE_KEY_ID, keyIdPolicy)),
        keyIdPolicy);
  }

  /**
   * O filtro das rotas públicas, logo antes da cadeia do Spring Security e depois do teto de corpo
   * da {@code /v1}: o corpo e o formulário com arquivo só são lidos no despacho, depois do limite.
   */
  @Bean
  FilterRegistrationBean<PublicRouteLimitFilter> publicRouteLimitFilter(
      @Qualifier("requestMappingHandlerMapping")
          ObjectProvider<RequestMappingHandlerMapping> mapping,
      PublicRouteRateLimiter limiter,
      JsonMapper json) {
    FilterRegistrationBean<PublicRouteLimitFilter> registration =
        new FilterRegistrationBean<>(
            new PublicRouteLimitFilter(new PublicRoutes(mapping::getObject), limiter, json));
    registration.setOrder(PUBLIC_ROUTES_ORDER);
    registration.setDispatcherTypes(DispatcherType.REQUEST);
    return registration;
  }
}
