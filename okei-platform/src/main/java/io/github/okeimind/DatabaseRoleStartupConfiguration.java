package io.github.okeimind;

import io.github.okeimind.shared.DatabaseRoleStartupCheck;
import io.github.okeimind.shared.PoolTimeouts;
import java.time.Duration;
import java.util.Properties;
import org.springframework.beans.factory.ListableBeanFactory;
import org.springframework.boot.flyway.autoconfigure.FlywayConfigurationCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Lazy;
import org.springframework.core.annotation.Order;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;

/**
 * A conferência do papel de conexão ({@link DatabaseRoleStartupCheck}) e o prazo das conexões das
 * migrações, em todo processo. A {@link OkeiApplication} e a ferramenta de operação importam esta
 * classe direto. Ela não é configuração automática, porque {@code spring.autoconfigure.exclude}
 * tiraria a recusa.
 */
@Configuration(proxyBeanMethods = false)
public class DatabaseRoleStartupConfiguration {

  /** Prazo para abrir a conexão das migrações do banco principal. */
  static final String MIGRATION_CONNECT_TIMEOUT = "okei.database.migration-connect-timeout";

  @Bean
  @Lazy(false)
  DatabaseRoleStartupCheck databaseRoleStartupCheck(
      ListableBeanFactory beans, Environment environment) {
    return new DatabaseRoleStartupCheck(beans, environment);
  }

  /**
   * O Spring Boot monta para o usuário das migrações uma fonte de conexões à parte do pool, que não
   * leva os prazos dele.
   */
  @Bean
  @Order(0)
  FlywayConfigurationCustomizer migrationConnectTimeout(Environment environment) {
    return configuration -> {
      if (configuration.getDataSource() instanceof SimpleDriverDataSource source) {
        Properties properties = new Properties();
        properties.putAll(
            PoolTimeouts.forMigrations(
                MIGRATION_CONNECT_TIMEOUT,
                environment.getProperty(
                    MIGRATION_CONNECT_TIMEOUT, Duration.class, Duration.ofSeconds(10))));
        source.setConnectionProperties(properties);
      }
    };
  }
}
