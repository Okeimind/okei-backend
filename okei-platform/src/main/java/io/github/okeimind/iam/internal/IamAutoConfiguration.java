package io.github.okeimind.iam.internal;

import io.github.okeimind.iam.ApiKeyAuthenticator;
import io.github.okeimind.iam.CredentialRecheck;
import io.github.okeimind.iam.LastUsedWriter;
import io.github.okeimind.tenancy.TenantContext;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import javax.sql.DataSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnSingleCandidate;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Profile;

/**
 * Autenticação por chave de API, só quando a aplicação tem banco e {@link TenantContext}. Sem
 * banco, não há autenticador, e a cadeia da API recusa toda requisição com 401.
 *
 * <p>O teto do cache vem de {@code okei.iam.credential-cache.max-entries} (padrão 10.000 entradas).
 * A validade de cada entrada é fixa, de 15 segundos.
 *
 * <p>No papel {@code api}, o último uso é anotado em memória e gravado a cada {@code
 * okei.iam.last-used.flush-interval} (padrão 5 minutos, teto de 15) e no desligamento ordenado.
 */
@AutoConfiguration(
    after = DataSourceAutoConfiguration.class,
    afterName = "io.github.okeimind.tenancy.internal.TenancyAutoConfiguration")
public class IamAutoConfiguration {

  /** Espera pela última gravação do último uso, bem abaixo dos 30 s da fase de parada do Spring. */
  private static final Duration STOP_DEADLINE = Duration.ofSeconds(5);

  @Bean
  @ConditionalOnSingleCandidate(DataSource.class)
  CredentialResolver credentialResolver(DataSource dataSource) {
    return new CredentialResolver(dataSource);
  }

  @Bean
  @ConditionalOnSingleCandidate(DataSource.class)
  TargetAccountRepository targetAccountRepository(DataSource dataSource) {
    return new TargetAccountRepository(dataSource);
  }

  @Bean
  @ConditionalOnBean({CredentialResolver.class, TargetAccountRepository.class, TenantContext.class})
  ApiKeyAuthenticator apiKeyAuthenticator(
      CredentialResolver resolver,
      TargetAccountRepository targetAccounts,
      TenantContext tenants,
      Clock clock,
      ObjectProvider<LastUsedAccumulator> uses,
      @Value("${okei.iam.credential-cache.max-entries:10000}") int maxEntries) {
    return new KeyAuthenticator(
        new CredentialCache(clock, maxEntries),
        resolver,
        new SecretComparator(),
        targetAccounts,
        tenants,
        clock,
        uses.stream().map(CredentialUses.class::cast).findFirst().orElse(CredentialUses.NONE));
  }

  @Bean
  @ConditionalOnBean(CredentialResolver.class)
  CredentialRecheck credentialRecheck(CredentialResolver resolver, Clock clock) {
    return new DatabaseCredentialRecheck(resolver, clock);
  }

  @Bean
  @Profile("api")
  @ConditionalOnSingleCandidate(DataSource.class)
  LastUsedRepository lastUsedRepository(DataSource dataSource) {
    return new LastUsedRepository(dataSource);
  }

  @Bean
  @ConditionalOnBean({LastUsedRepository.class, TenantContext.class})
  LastUsedWriter lastUsedWriter(TenantContext tenants, LastUsedRepository repository) {
    return new TenantLastUsedWriter(tenants, repository);
  }

  @Bean
  @ConditionalOnBean(LastUsedWriter.class)
  LastUsedAccumulator lastUsedAccumulator(
      LastUsedWriter writer, ObjectProvider<MeterRegistry> registry) {
    return new LastUsedAccumulator(writer, registry.getIfAvailable(SimpleMeterRegistry::new));
  }

  @Bean
  @ConditionalOnBean(LastUsedAccumulator.class)
  LastUsedFlusher lastUsedFlusher(
      LastUsedAccumulator accumulator,
      @Value("${okei.iam.last-used.flush-interval:5m}") Duration interval) {
    return new LastUsedFlusher(accumulator, interval, STOP_DEADLINE);
  }
}
