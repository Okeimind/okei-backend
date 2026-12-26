package io.github.okeimind.privacy.internal.keys;

import com.zaxxer.hikari.HikariDataSource;
import io.github.okeimind.privacy.KeyService;
import io.github.okeimind.privacy.KmsPort;
import io.github.okeimind.shared.PoolTimeouts;
import java.time.Clock;
import java.time.Duration;
import java.util.Objects;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.configuration.FluentConfiguration;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;

/**
 * Keystore e {@link KeyService}, só nos perfis {@code api}, {@code worker} e {@code seal}. No
 * {@code validator} não há bean nem leitura de {@code okei.keystore.*}.
 *
 * <p>O pool do keystore vem de {@code okei.keystore.datasource.*} (padrões em {@code
 * application-keystore.yml}) e nunca é o {@code DataSource} primário. Sem URL, usuário e senha, ou
 * sem nenhum {@link KmsPort}, a aplicação não sobe. Com {@code okei.keystore.flyway.enabled=true}
 * (perfil {@code local}), as migrações de {@code db/keystore} rodam na subida com o usuário de
 * {@code okei.keystore.flyway.*}.
 */
@AutoConfiguration
@Profile({"api", "worker", "seal"})
public class KeysAutoConfiguration {

  static final String DATASOURCE = "okei.keystore.datasource.";
  static final String FLYWAY = "okei.keystore.flyway.";
  static final String MIGRATION_CONNECT_TIMEOUT = FLYWAY + "connect-timeout";

  /** O de resposta fica acima do {@code statement_timeout} do {@code ks_app}. */
  static final PoolTimeouts TIMEOUTS =
      new PoolTimeouts(Duration.ofSeconds(2), Duration.ofSeconds(5), Duration.ofSeconds(3));

  static final Duration CONNECTION_WAIT = Duration.ofSeconds(2);

  @Bean(destroyMethod = "close")
  KeystoreDatabase keystoreDatabase(Environment environment) {
    String url = required(environment, DATASOURCE + "url");
    String username = required(environment, DATASOURCE + "username");
    String password = required(environment, DATASOURCE + "password");
    if (url.equals(environment.getProperty("spring.datasource.url"))) {
      throw new IllegalStateException(
          DATASOURCE + "url must point to the keystore, not to the main database");
    }
    if (environment.getProperty(FLYWAY + "enabled", Boolean.class, false)) {
      migrations(environment, url).load().migrate();
    }
    HikariDataSource dataSource = new HikariDataSource();
    dataSource.setPoolName("okei-keystore");
    dataSource.setJdbcUrl(url);
    dataSource.setUsername(username);
    dataSource.setPassword(password);
    // O detalhe do servidor numa violação de restrição traz a linha, com a wrapped_key
    dataSource.addDataSourceProperty("logServerErrorDetail", "false");
    dataSource.setMaximumPoolSize(
        environment.getProperty(DATASOURCE + "maximum-pool-size", Integer.class, 4));
    dataSource.setConnectionTimeout(
        environment
            .getProperty(DATASOURCE + "connection-timeout", Duration.class, CONNECTION_WAIT)
            .toMillis());
    dataSource.setValidationTimeout(
        environment
            .getProperty(DATASOURCE + "validation-timeout", Duration.class, PoolTimeouts.VALIDATION)
            .toMillis());
    PoolTimeouts.of(environment, DATASOURCE, TIMEOUTS).applyTo(dataSource);
    return new KeystoreDatabase(dataSource);
  }

  static FluentConfiguration migrations(Environment environment, String url) {
    return Flyway.configure()
        .jdbcProperties(
            PoolTimeouts.forMigrations(
                MIGRATION_CONNECT_TIMEOUT,
                environment.getProperty(
                    MIGRATION_CONNECT_TIMEOUT, Duration.class, Duration.ofSeconds(10))))
        .dataSource(
            url, required(environment, FLYWAY + "user"), required(environment, FLYWAY + "password"))
        .locations("classpath:db/keystore");
  }

  @Bean
  JdbcSignerKeyRepository signerKeyRepository(KeystoreDatabase keystore) {
    return new JdbcSignerKeyRepository(keystore.dataSource());
  }

  @Bean
  KeyService keyService(
      JdbcSignerKeyRepository repository, ObjectProvider<KmsPort> kms, Clock clock) {
    KmsPort port = kms.getIfUnique();
    if (port == null) {
      throw new IllegalStateException(
          "No KmsPort is configured; the api, worker and seal profiles do not start without one");
    }
    return new KeyService(repository, port, clock);
  }

  @Bean
  KeyCacheSweeper keyCacheSweeper(KeyService keyService) {
    return new KeyCacheSweeper(keyService, KeyCacheSweeper.INTERVAL);
  }

  private static String required(Environment environment, String name) {
    String value = environment.getProperty(name);
    if (value == null || value.isBlank()) {
      throw new IllegalStateException(name + " is required in the api, worker and seal profiles");
    }
    return Objects.requireNonNull(value);
  }
}
