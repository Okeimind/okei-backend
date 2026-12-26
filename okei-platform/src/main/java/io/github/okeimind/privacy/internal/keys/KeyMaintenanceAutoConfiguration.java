package io.github.okeimind.privacy.internal.keys;

import com.zaxxer.hikari.HikariDataSource;
import io.github.okeimind.privacy.DestructionVerifier;
import io.github.okeimind.shared.ControlRuns;
import io.github.okeimind.shared.ControlStartupRun;
import io.github.okeimind.shared.PoolTimeouts;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import javax.sql.DataSource;
import net.javacrumbs.shedlock.core.LockProvider;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.scheduling.config.TaskManagementConfigUtils;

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

  /** O de resposta fica acima do {@code statement_timeout} do {@code ks_maintainer}. */
  static final PoolTimeouts TIMEOUTS =
      new PoolTimeouts(Duration.ofSeconds(5), Duration.ofSeconds(40), Duration.ofSeconds(6));

  static final Duration CONNECTION_WAIT = Duration.ofSeconds(5);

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
    dataSource.setConnectionTimeout(
        environment
            .getProperty(MAINTENANCE + "connection-timeout", Duration.class, CONNECTION_WAIT)
            .toMillis());
    dataSource.setValidationTimeout(
        environment
            .getProperty(
                MAINTENANCE + "validation-timeout", Duration.class, PoolTimeouts.VALIDATION)
            .toMillis());
    PoolTimeouts.of(environment, MAINTENANCE, TIMEOUTS).applyTo(dataSource);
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
      KeystoreRewrite rewrite,
      ObjectProvider<DestructionVerifier> verifier,
      ObjectProvider<DataSource> dataSource,
      Clock clock) {
    DestructionVerifier available = verifier.getIfAvailable();
    return new KeyMaintenanceSchedules(
        rewrite,
        available,
        available == null ? null : new ControlRuns(dataSource.getObject(), clock));
  }

  /** A idade da última verificação sai da conclusão gravada, e não da subida do processo. */
  @Bean
  @ConditionalOnBean(DestructionVerifier.class)
  SmartInitializingSingleton destructionLastVerification(
      DestructionVerifier verifier, DataSource dataSource, Clock clock) {
    ControlRuns runs = new ControlRuns(dataSource, clock);
    return () ->
        runs.last(ControlRuns.Control.DESTRUCTION_VERIFIER, ControlRuns.ALL)
            .ifPresent(verifier::restored);
  }

  /**
   * A primeira verificação de destruição, pelo tempo que falta, repetida até concluir. Existe
   * sempre que as tarefas agendadas existem, e nenhuma propriedade a desliga.
   */
  @Bean
  @ConditionalOnBean(
      value = DestructionVerifier.class,
      name = TaskManagementConfigUtils.SCHEDULED_ANNOTATION_PROCESSOR_BEAN_NAME)
  ControlStartupRun destructionVerifierStartupRun(
      KeyMaintenanceSchedules schedules,
      DataSource dataSource,
      Clock clock,
      Environment environment) {
    String cron =
        environment.getProperty(
            KeyMaintenanceSchedules.VERIFIER_CRON, KeyMaintenanceSchedules.DEFAULT_VERIFIER_CRON);
    return new ControlStartupRun(
        new ControlRuns(dataSource, clock),
        ControlRuns.Control.DESTRUCTION_VERIFIER,
        List.of(ControlRuns.ALL),
        () ->
            LargestCronGap.of(cron, clock.instant(), KeyMaintenanceSchedules.LARGEST_VERIFIER_GAP),
        ControlStartupRun.retryInterval(environment),
        (environmentName, known) -> schedules.verifyDestructionsAtStartup(known));
  }
}
