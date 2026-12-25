package io.github.okeimind;

import io.github.okeimind.shared.DatabaseRoleStartupCheck;
import org.springframework.beans.factory.ListableBeanFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Lazy;
import org.springframework.core.env.Environment;

/**
 * A conferência do papel de conexão ({@link DatabaseRoleStartupCheck}) em todo processo. A {@link
 * OkeiApplication} e a ferramenta de operação importam esta classe direto. Ela não é configuração
 * automática, porque {@code spring.autoconfigure.exclude} tiraria a recusa.
 */
@Configuration(proxyBeanMethods = false)
public class DatabaseRoleStartupConfiguration {

  @Bean
  @Lazy(false)
  DatabaseRoleStartupCheck databaseRoleStartupCheck(
      ListableBeanFactory beans, Environment environment) {
    return new DatabaseRoleStartupCheck(beans, environment);
  }
}
