package io.github.okeimind.privacy;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.db.KeystorePostgres;
import io.github.okeimind.db.MigratedPostgres;
import io.github.okeimind.privacy.internal.keys.KeystoreRewrite;
import io.github.okeimind.privacy.internal.keys.KeystoreRewrite.Round;
import io.github.okeimind.privacy.internal.keys.KeystoreWalCycle;
import io.github.okeimind.shared.MutableClock;
import io.github.okeimind.shared.UuidV7Generator;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import net.javacrumbs.shedlock.core.LockProvider;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.Banner;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * A reescrita do contexto do perfil {@code worker}, com o keystore configurado, tem o ciclo de WAL:
 * a rodada do bean, depois da última partição, grava {@code pending_since} na linha {@code
 * wal_cycle} e o ciclo o consome na mesma rodada, com {@code succeeded_at} no instante do relógio.
 * Uma ligação que passasse o ciclo nulo deixaria {@code pending_since} gravado e {@code
 * succeeded_at} nulo. O teste não liga o laço de tarefas: a rodada é chamada pelo bean.
 */
@Testcontainers
class KeystoreWorkerWalCycleIT {

  private static final MutableClock CLOCK =
      new MutableClock(Instant.parse("2026-12-13T03:00:00.500Z"), ZoneOffset.UTC);

  @Container private static final PostgreSQLContainer MAIN = MigratedPostgres.newContainer();
  @Container private static final PostgreSQLContainer KEYSTORE = KeystorePostgres.newContainer();

  private static KeystorePostgres keystore;
  private static ConfigurableApplicationContext worker;

  @BeforeAll
  static void start() throws SQLException {
    MigratedPostgres main = MigratedPostgres.migrate(MAIN);
    keystore = KeystorePostgres.migrate(KEYSTORE);
    worker =
        new SpringApplicationBuilder(WorkerApplication.class)
            .profiles("worker", "test")
            .initializers(KeystoreTestSupport.inMemoryKms())
            .web(WebApplicationType.NONE)
            .bannerMode(Banner.Mode.OFF)
            .run(
                "--spring.autoconfigure.exclude=",
                "--spring.flyway.enabled=false",
                "--spring.datasource.url=" + MAIN.getJdbcUrl(),
                "--spring.datasource.username=app_worker",
                "--spring.datasource.password=" + main.passwordOf("app_worker"),
                "--okei.environment=test",
                "--okei.jobs.enabled=false",
                "--okei.keystore.datasource.url=" + keystore.jdbcUrl(),
                "--okei.keystore.datasource.username=ks_app",
                "--okei.keystore.datasource.password=" + keystore.passwordOf("ks_app"),
                "--okei.keystore.maintenance.username=ks_maintainer",
                "--okei.keystore.maintenance.password=" + keystore.passwordOf("ks_maintainer"));
  }

  @AfterAll
  static void stop() {
    if (worker != null) {
      worker.close();
    }
  }

  @Test
  void rewriteBeanOfTheWorkerRunsTheWalCycleAfterTheLastPartition() throws Exception {
    KeystoreRewrite rewrite = worker.getBean(KeystoreRewrite.class);
    long beatBefore = walCycle().beat();

    Round round = rewrite.run();

    assertThat(round.allRewritten()).isTrue();
    assertThat(round.walCycle()).as("o bean do worker tem ciclo de WAL").isPresent();
    assertThat(round.walCycle().orElseThrow().outcome())
        .isEqualTo(KeystoreWalCycle.Outcome.COMPLETED);
    WalCycleRow row = walCycle();
    assertThat(row.succeededAt())
        .as("o ciclo consumiu o pedido gravado no fim da rodada")
        .isEqualTo(CLOCK.instant());
    assertThat(row.pendingSince()).isNull();
    assertThat(row.beat()).isGreaterThan(beatBefore);
  }

  private record WalCycleRow(
      @Nullable Instant pendingSince, @Nullable Instant succeededAt, long beat) {}

  private static WalCycleRow walCycle() throws SQLException {
    try (Connection admin = keystore.admin();
        Statement statement = admin.createStatement();
        ResultSet result =
            statement.executeQuery(
                "SELECT pending_since, succeeded_at, beat FROM maintenance_run"
                    + " WHERE task = '"
                    + KeystoreWalCycle.TASK
                    + "'")) {
      result.next();
      return new WalCycleRow(
          instant(result.getObject(1, java.time.OffsetDateTime.class)),
          instant(result.getObject(2, java.time.OffsetDateTime.class)),
          result.getLong(3));
    }
  }

  private static @Nullable Instant instant(java.time.@Nullable OffsetDateTime value) {
    return value == null ? null : value.toInstant();
  }

  /** Worker com o relógio do teste e um ShedLock que não trava nada: o laço não é ligado. */
  @EnableAutoConfiguration
  static class WorkerApplication {

    @Bean
    Clock clock() {
      return CLOCK;
    }

    @Bean
    UuidV7Generator uuidV7Generator(Clock clock) {
      return new UuidV7Generator(clock);
    }

    @Bean
    LockProvider testLockProvider() {
      return configuration -> Optional.empty();
    }
  }
}
