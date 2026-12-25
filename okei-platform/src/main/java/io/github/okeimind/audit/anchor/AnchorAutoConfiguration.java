package io.github.okeimind.audit.anchor;

import io.github.okeimind.audit.verify.VerifierOptions;
import io.github.okeimind.shared.ControlRuns;
import io.github.okeimind.shared.ControlStartupRun;
import io.github.okeimind.shared.TimestampPort;
import io.github.okeimind.shared.WormCompliance;
import io.github.okeimind.shared.WormPort;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import javax.sql.DataSource;
import net.javacrumbs.shedlock.core.LockProvider;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnSingleCandidate;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.scheduling.config.TaskManagementConfigUtils;

/**
 * Liga o job de checkpoint e a conferência diária contra a WORM só no perfil {@code worker}, com o
 * banco principal, o laço de tarefas recorrentes (ShedLock), a {@link WormPort} e a {@link
 * TimestampPort}. Nos perfis {@code api}, {@code seal} e {@code validator} não há bean do job, da
 * conferência nem da escrita em {@code checkpoints/}. Fora do modo local, o {@code worker} não sobe
 * sem a {@code WormPort} nem sem a TSA, e por isso o job sempre existe nele.
 *
 * <p>A subida é recusada quando {@code okei.audit.anchor.lock-at-most-for} não passa da soma dos
 * prazos da TSA ({@code okei.tsa.connect-timeout} e {@code okei.tsa.read-timeout}) e da WORM nos
 * dois ambientes.
 */
@AutoConfiguration(
    after = DataSourceAutoConfiguration.class,
    afterName = {
      "io.github.okeimind.ops.internal.jobs.JobsBackgroundAutoConfiguration",
      "io.github.okeimind.shared.adapters.worm.LocalWormAutoConfiguration",
      "io.github.okeimind.shared.adapters.worm.S3WormAutoConfiguration",
      "io.github.okeimind.shared.adapters.tsa.TsaAutoConfiguration"
    })
@Profile("worker")
@ConditionalOnBean({LockProvider.class, WormPort.class, TimestampPort.class})
@ConditionalOnSingleCandidate(DataSource.class)
@EnableConfigurationProperties(AnchorProperties.class)
public class AnchorAutoConfiguration {

  /** Prazos da TSA lidos da configuração, com os padrões da porta do carimbo. */
  static final String TSA_CONNECT_TIMEOUT = "okei.tsa.connect-timeout";

  static final String TSA_READ_TIMEOUT = "okei.tsa.read-timeout";
  static final Duration DEFAULT_TSA_CONNECT_TIMEOUT = Duration.ofSeconds(5);
  static final Duration DEFAULT_TSA_READ_TIMEOUT = Duration.ofSeconds(10);

  @Bean
  AnchorMetrics anchorMetrics(ObjectProvider<MeterRegistry> registry, Clock clock) {
    return new AnchorMetrics(registry.getIfAvailable(SimpleMeterRegistry::new), clock);
  }

  @Bean
  Checkpointer anchorCheckpointer(
      DataSource dataSource,
      WormPort worm,
      TimestampPort timestamps,
      Clock clock,
      AnchorMetrics metrics,
      AnchorProperties properties,
      Environment environment) {
    Binder binder = Binder.get(environment);
    properties.requireLockCovers(
        binder.bind(TSA_CONNECT_TIMEOUT, Duration.class).orElse(DEFAULT_TSA_CONNECT_TIMEOUT),
        binder.bind(TSA_READ_TIMEOUT, Duration.class).orElse(DEFAULT_TSA_READ_TIMEOUT));
    return new Checkpointer(
        new JdbcAnchorStore(dataSource), worm, timestamps, clock, metrics, Checkpointer.Hooks.NONE);
  }

  @Bean
  AnchorJob anchorJob(Checkpointer checkpointer) {
    return new AnchorJob(checkpointer);
  }

  /** Roda antes da primeira tarefa agendada: a idade do último checkpoint não espera a rodada. */
  @Bean
  SmartInitializingSingleton anchorLastCheckpoints(Checkpointer checkpointer) {
    return checkpointer::publishLastCheckpoints;
  }

  @Bean
  AnchorConference anchorConference(
      DataSource dataSource,
      WormPort worm,
      Clock clock,
      AnchorMetrics metrics,
      Environment environment) {
    return new AnchorConference(
        new JdbcAnchorStore(dataSource),
        worm,
        WormCompliance.from(environment),
        VerifierOptions.from(environment).gapLimit(),
        clock,
        metrics,
        new ControlRuns(dataSource, clock));
  }

  @Bean
  AnchorConferenceJob anchorConferenceJob(
      AnchorConference conference, DataSource dataSource, Clock clock) {
    return new AnchorConferenceJob(conference, new ControlRuns(dataSource, clock));
  }

  /** A idade da última conferência sai da conclusão gravada, e não da subida do processo. */
  @Bean
  SmartInitializingSingleton anchorLastConferences(
      DataSource dataSource, Clock clock, AnchorMetrics metrics) {
    ControlRuns runs = new ControlRuns(dataSource, clock);
    return () ->
        AnchorJob.ENVIRONMENTS.forEach(environment ->
            runs.last(ControlRuns.Control.ANCHOR_CONFERENCE, environment)
                .ifPresent(last -> metrics.conferenceFound(environment, last)));
  }

  /**
   * A primeira conferência de cada ambiente, pelo tempo que falta, repetida até concluir. Existe
   * sempre que as tarefas agendadas existem, e nenhuma propriedade a desliga.
   */
  @Bean
  @ConditionalOnBean(name = TaskManagementConfigUtils.SCHEDULED_ANNOTATION_PROCESSOR_BEAN_NAME)
  ControlStartupRun anchorConferenceStartupRun(
      AnchorConferenceJob job,
      DataSource dataSource,
      Clock clock,
      AnchorProperties properties,
      Environment environment) {
    return new ControlStartupRun(
        new ControlRuns(dataSource, clock),
        ControlRuns.Control.ANCHOR_CONFERENCE,
        AnchorJob.ENVIRONMENTS,
        properties::conferenceInterval,
        ControlStartupRun.retryInterval(environment),
        job::conferAtStartup);
  }
}
