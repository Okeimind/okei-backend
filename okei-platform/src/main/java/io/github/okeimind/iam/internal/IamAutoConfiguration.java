package io.github.okeimind.iam.internal;

import io.github.okeimind.iam.ApiKeyAuthenticator;
import io.github.okeimind.tenancy.TenantContext;
import java.time.Clock;
import javax.sql.DataSource;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnSingleCandidate;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.context.annotation.Bean;

/**
 * Autenticação por chave de API, só quando a aplicação tem banco e {@link TenantContext}. Sem
 * banco, não há autenticador, e a cadeia da API recusa toda requisição com 401.
 *
 * <p>O teto do cache vem de {@code okei.iam.credential-cache.max-entries} (padrão 10.000 entradas).
 * A validade de cada entrada é fixa, de 15 segundos.
 */
@AutoConfiguration(
    after = DataSourceAutoConfiguration.class,
    afterName = "io.github.okeimind.tenancy.internal.TenancyAutoConfiguration")
public class IamAutoConfiguration {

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
      @Value("${okei.iam.credential-cache.max-entries:10000}") int maxEntries) {
    return new KeyAuthenticator(
        new CredentialCache(clock, maxEntries),
        resolver,
        new SecretComparator(),
        targetAccounts,
        tenants,
        clock);
  }
}
