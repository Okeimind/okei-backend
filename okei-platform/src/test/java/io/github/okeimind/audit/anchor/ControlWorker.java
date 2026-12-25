package io.github.okeimind.audit.anchor;

import io.github.okeimind.db.KeystorePostgres;
import io.github.okeimind.db.MigratedPostgres;
import io.github.okeimind.privacy.KeystoreTestSupport;
import io.github.okeimind.shared.ControlStartupRun;
import io.github.okeimind.shared.MutableClock;
import io.github.okeimind.shared.UuidV7Generator;
import io.github.okeimind.shared.WormPort;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import org.springframework.boot.Banner;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.support.GenericApplicationContext;

/**
 * Um {@code worker} dos testes das rodadas da subida, com o laço de tarefas e a trava do ShedLock
 * de verdade, sobre os dois bancos do teste. O relógio da aplicação fica dez horas à frente: o que
 * medir o tempo decorrido por ele, e não pelo banco, erra a espera.
 */
final class ControlWorker implements AutoCloseable {

  static final String VERIFIER = "destructionVerifierStartupRun";
  static final String CONFERENCE = "anchorConferenceStartupRun";

  private static final Duration APP_AHEAD = Duration.ofHours(10);

  final ConfigurableApplicationContext context;

  private ControlWorker(ConfigurableApplicationContext context) {
    this.context = context;
  }

  static ControlWorker start(
      MigratedPostgres main, KeystorePostgres keystore, WormPort worm, String... properties)
      throws SQLException {
    List<String> arguments =
        new ArrayList<>(
            List.of(
                "--spring.autoconfigure.exclude=",
                "--spring.flyway.enabled=false",
                "--spring.datasource.url=" + main.container().getJdbcUrl(),
                "--spring.datasource.username=app_worker",
                "--spring.datasource.password=" + main.passwordOf("app_worker"),
                "--okei.environment=test",
                "--okei.jobs.enabled=true",
                "--okei.jobs.poll-interval=1h",
                "--okei.keystore.datasource.url=" + keystore.jdbcUrl(),
                "--okei.keystore.datasource.username=ks_app",
                "--okei.keystore.datasource.password=" + keystore.passwordOf("ks_app"),
                "--okei.keystore.maintenance.username=ks_maintainer",
                "--okei.keystore.maintenance.password=" + keystore.passwordOf("ks_maintainer")));
    for (String property : properties) {
      arguments.add("--" + property);
    }
    return new ControlWorker(
        new SpringApplicationBuilder(WorkerApplication.class)
            .profiles("worker", "test")
            .initializers(KeystoreTestSupport.inMemoryKms())
            .initializers(context ->
                ((GenericApplicationContext) context).registerBean(WormPort.class, () -> worm))
            .web(WebApplicationType.NONE)
            .bannerMode(Banner.Mode.OFF)
            .run(arguments.toArray(String[]::new)));
  }

  ControlStartupRun startup(String bean) {
    return context.getBean(bean, ControlStartupRun.class);
  }

  /** Quanto falta para a primeira rodada, depois de agendada. */
  Duration untilFirstRun(String bean, String environment) throws Exception {
    await(() -> startup(bean).untilFirstRun(environment).isPresent());
    return startup(bean).untilFirstRun(environment).orElseThrow();
  }

  void awaitFirstRun(String bean, String environment) throws Exception {
    await(() -> startup(bean).firstRunFinished(environment));
  }

  /** Espera a condição por até um minuto. */
  static void await(Callable<Boolean> condition) throws Exception {
    long deadline = System.nanoTime() + Duration.ofMinutes(1).toNanos();
    while (!condition.call()) {
      if (System.nanoTime() > deadline) {
        throw new AssertionError("condition not met within one minute");
      }
      Thread.sleep(50);
    }
  }

  @Override
  public void close() {
    context.close();
  }

  @EnableAutoConfiguration
  static class WorkerApplication {

    @Bean
    Clock clock() {
      return new MutableClock(Instant.now().plus(APP_AHEAD), ZoneOffset.UTC);
    }

    @Bean
    UuidV7Generator uuidV7Generator(Clock clock) {
      return new UuidV7Generator(clock);
    }
  }
}
