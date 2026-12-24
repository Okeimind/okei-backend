package io.github.okeimind.iam.internal;

import io.github.okeimind.iam.OrganizationCredentials;
import io.github.okeimind.iam.operator.OperatorIdentity;
import io.github.okeimind.iam.operator.Operators;
import java.time.Clock;
import javax.sql.DataSource;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Profile;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * Identidade e cadastro de operadores e emissão de credencial de organização, só no perfil {@code
 * ops}. A configuração não está na lista geral de configurações automáticas: só a ferramenta de
 * operação a importa.
 */
@AutoConfiguration(
    after = DataSourceAutoConfiguration.class,
    afterName = "io.github.okeimind.tenancy.internal.TenancyAutoConfiguration")
@Profile("ops")
public class OperatorAutoConfiguration {

  @Bean
  OperatorRepository operatorRepository(DataSource dataSource) {
    return new JdbcOperatorRepository(dataSource);
  }

  @Bean
  OperatorIdentity operatorIdentity(OperatorRepository operators) {
    return new OperatorIdentity(operators);
  }

  @Bean
  Operators operators(
      OperatorRepository operators,
      OperatorIdentity identity,
      PlatformTransactionManager transactions,
      Clock clock) {
    return new Operators(operators, identity, transactions, clock);
  }

  @Bean
  OrganizationCredentials organizationCredentials(DataSource dataSource) {
    return new JdbcOrganizationCredentials(dataSource, new SecureApiKeyGenerator());
  }
}
