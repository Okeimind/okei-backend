package io.github.okeimind.audit.anchor;

import static io.github.okeimind.audit.anchor.AnchorRig.PRODUCTION;
import static io.github.okeimind.audit.anchor.AnchorRig.SANDBOX;
import static io.github.okeimind.shared.ControlRuns.ALL;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.db.ControlRunFixture;
import io.github.okeimind.db.KeystorePostgres;
import io.github.okeimind.db.MigratedPostgres;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Um {@code worker} que reinicia a cada 20 h, com os controles de 24 em 24 h. Contado da subida, o
 * intervalo inteiro nunca se completaria, e a rodada chegaria com 44 h. Pela conclusão gravada, ela
 * sai 4 h depois da subida, e a idade fica abaixo das 26 h do alerta. A idade máxima vai para um
 * relatório em {@code target/}.
 */
@Testcontainers
class ControlRestartLoopIT {

  private static final Duration UPTIME = Duration.ofHours(20);
  private static final Duration ALERT = Duration.ofHours(26);
  private static final Duration SLACK = Duration.ofMinutes(2);
  private static final Path REPORT = Path.of("target", "control-restart-loop.txt");

  private record Series(String control, String environment, String bean) {}

  private static final List<Series> SERIES =
      List.of(
          new Series("anchor_conference", PRODUCTION, ControlWorker.CONFERENCE),
          new Series("anchor_conference", SANDBOX, ControlWorker.CONFERENCE),
          new Series("destruction_verifier", ALL, ControlWorker.VERIFIER));

  @Container private static final PostgreSQLContainer MAIN = MigratedPostgres.newContainer();
  @Container private static final PostgreSQLContainer KEYSTORE = KeystorePostgres.newContainer();

  private static MigratedPostgres main;
  private static KeystorePostgres keystore;
  private static ControlRunFixture runs;

  @BeforeAll
  static void migrate() {
    main = MigratedPostgres.migrate(MAIN);
    keystore = KeystorePostgres.migrate(KEYSTORE);
    runs = new ControlRunFixture(main);
  }

  @BeforeEach
  void clear() throws Exception {
    runs.clear();
  }

  private static void concludedAgo(String ago) throws Exception {
    for (Series series : SERIES) {
      runs.concludedAgo(series.control(), series.environment(), ago);
    }
  }

  @Test
  void restartingEveryTwentyHoursStillRunsBothControlsWithinTheDay() throws Exception {
    Duration oldest = Duration.ZERO;
    for (int restart = 1; restart <= 3; restart++) {
      concludedAgo(UPTIME.toHours() + " hours");
      try (ControlWorker worker = ControlWorker.start(main, keystore, HoldingWorm.open())) {
        for (Series series : SERIES) {
          Duration wait = worker.untilFirstRun(series.bean(), series.environment());
          double ago = runs.row(series.control(), series.environment()).orElseThrow().secondsAgo();
          Duration age = wait.plusMillis(Math.round(ago * 1000));
          assertThat(wait)
              .as("%s, subida %s", series, restart)
              .isBetween(Duration.ofHours(4).minus(SLACK), Duration.ofHours(4));
          assertThat(wait).as("a rodada sai antes do reinício seguinte").isLessThan(UPTIME);
          assertThat(age).isLessThan(Duration.ofHours(24).plus(SLACK)).isLessThan(ALERT);
          oldest = age.compareTo(oldest) > 0 ? age : oldest;
        }
      }
    }
    Files.createDirectories(REPORT.getParent());
    Files.writeString(REPORT, "idade máxima da conclusão com reinício a cada 20 h: " + oldest);
  }

  @Test
  void aConclusionPastTheIntervalRunsRightAfterTheRestart() throws Exception {
    concludedAgo("25 hours");
    try (ControlWorker worker = ControlWorker.start(main, keystore, HoldingWorm.open())) {
      for (Series series : SERIES) {
        worker.awaitFirstRun(series.bean(), series.environment());
        ControlRunFixture.Row row = runs.row(series.control(), series.environment()).orElseThrow();
        assertThat(row.conclusions()).as(series.toString()).isEqualTo(2);
        assertThat(row.secondsAgo()).isLessThan(120);
      }
    }
  }
}
