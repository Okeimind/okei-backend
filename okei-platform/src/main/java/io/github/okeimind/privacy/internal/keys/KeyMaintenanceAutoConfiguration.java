package io.github.okeimind.privacy.internal.keys;

import com.zaxxer.hikari.HikariDataSource;
import io.github.okeimind.privacy.DestructionVerifier;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import net.javacrumbs.shedlock.core.LockProvider;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;

/**
 * Tarefas diárias do keystore no perfil {@code worker}, quando o laço de tarefas recorrentes está
 * ligado (ShedLock): a reescrita da {@code signer_key} e o verificador de destruição. A reescrita
 * usa o papel {@code ks_maintainer}, de {@code okei.keystore.maintenance.username} e {@code
 * .password}, no banco de {@code okei.keystore.datasource.url} (ou de {@code
 * okei.keystore.maintenance.url}); sem usuário e senha, o {@code worker} não sobe.
 */
@AutoConfiguration(
    after = {KeysAutoConfiguration.class, DestructionAutoConfiguration.class},
    afterName = "io.github.okeimind.ops.internal.jobs.JobsBackgroundAutoConfiguration")
@Profile("worker")
@ConditionalOnBean({LockProvider.class, KeystoreDatabase.class})
public class KeyMaintenanceAutoConfiguration {

  static final String MAINTENANCE = "okei.keystore.maintenance.";

  @Bean(destroyMethod = "close")
  KeystoreMaintenanceDatabase keystoreMaintenanceDatabase(Environment environment) {
    String url =
        environment.getProperty(
            MAINTENANCE + "url",
            environment.getProperty(KeysAutoConfiguration.DATASOURCE + "url", ""));
    String username = environment.getProperty(MAINTENANCE + "username", "");
    String password = environment.getProperty(MAINTENANCE + "password", "");
    if (url.isBlank() || username.isBlank() || password.isBlank()) {
      throw new IllegalStateException(
          MAINTENANCE + "username and .password are required in the worker profile");
    }
    HikariDataSource dataSource = new HikariDataSource();
    dataSource.setPoolName("okei-keystore-maintenance");
    dataSource.setJdbcUrl(url);
    dataSource.setUsername(username);
    dataSource.setPassword(password);
    dataSource.addDataSourceProperty("logServerErrorDetail", "false");
    dataSource.setMaximumPoolSize(1);
    dataSource.setMinimumIdle(0);
    return new KeystoreMaintenanceDatabase(dataSource);
  }

  @Bean
  KeystoreRewrite keystoreRewrite(
      KeystoreMaintenanceDatabase database,
      Clock clock,
      ObjectProvider<MeterRegistry> registry,
      Environment environment) {
    return new KeystoreRewrite(
        database.dataSource(),
        clock,
        registry.getIfAvailable(SimpleMeterRegistry::new),
        environment.getProperty(
            "okei.keystore.rewrite.lock-timeout",
            Duration.class,
            KeystoreRewrite.DEFAULT_LOCK_TIMEOUT),
        environment.getProperty(
            "okei.keystore.rewrite.retry-interval",
            Duration.class,
            KeystoreRewrite.DEFAULT_RETRY_INTERVAL),
        KeystoreRewrite.DURATION_CEILING);
  }

  /** Roda antes da primeira tarefa agendada: a idade de cada controle não espera a rodada. */
  @Bean
  SmartInitializingSingleton keystoreLastSuccesses(KeystoreRewrite rewrite) {
    return rewrite::publishLastSuccesses;
  }

  @Bean
  KeyMaintenanceSchedules keyMaintenanceSchedules(
      KeystoreRewrite rewrite, ObjectProvider<DestructionVerifier> verifier) {
    return new KeyMaintenanceSchedules(rewrite, verifier.getIfAvailable());
  }
}
