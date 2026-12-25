package io.github.okeimind.ops.jobs;

import static io.github.okeimind.ops.jobs.SchedulerLockFixture.task;
import static org.assertj.core.api.Assertions.assertThat;

import com.zaxxer.hikari.HikariDataSource;
import io.github.okeimind.db.MigratedPostgres;
import io.github.okeimind.ops.internal.jobs.SchedulerLocks;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import net.javacrumbs.shedlock.core.ClockProvider;
import net.javacrumbs.shedlock.core.LockProvider;
import net.javacrumbs.shedlock.core.SimpleLock;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * O corte da trava gravada além do prazo máximo da tarefa. Duas instâncias conectam como {@code
 * app_worker}, com a sessão em fusos diferentes; a segunda é a que tenta tomar a trava.
 */
@Testcontainers
class SchedulerLockLimitIT {

  private static final Duration TERM = Duration.ofMinutes(10);
  private static final Duration SHORT_TERM = Duration.ofSeconds(3);
  private static final Duration AHEAD = Duration.ofDays(30);

  @Container private static final PostgreSQLContainer POSTGRES = MigratedPostgres.newContainer();

  private static SchedulerLockFixture locks;
  private static HikariDataSource firstPool;
  private static HikariDataSource secondPool;

  private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
  private final String name = "test-" + UUID.randomUUID();
  private LockProvider first;
  private LockProvider second;

  @BeforeAll
  static void start() throws SQLException {
    locks = new SchedulerLockFixture(MigratedPostgres.migrate(POSTGRES));
    firstPool = locks.pool("America/Sao_Paulo");
    secondPool = locks.pool("Asia/Tokyo");
  }

  @AfterAll
  static void stop() {
    if (firstPool != null) {
      firstPool.close();
    }
    if (secondPool != null) {
      secondPool.close();
    }
  }

  @BeforeEach
  void providers() {
    first = SchedulerLocks.jdbc(firstPool, Clock.systemUTC(), new SimpleMeterRegistry());
    second = SchedulerLocks.jdbc(secondPool, Clock.systemUTC(), registry);
  }

  @AfterEach
  void restoreTheLibraryClock() {
    ClockProvider.setClock(Clock.systemUTC());
  }

  private double cuts(String task) {
    return registry.get(SchedulerLocks.LIMITED_METRIC).tag("task", task).counter().count();
  }

  /** O corte não solta a trava: ela só é tomada quando o prazo da tarefa passa. */
  @Test
  void aLockFromTheFutureIsCutToTheTermAndTakenOnlyWhenItEnds() throws Exception {
    locks.until(name, AHEAD);

    Instant before = locks.now();
    assertThat(second.lock(task(name, SHORT_TERM))).isEmpty();
    Instant cut = locks.row(name).lockUntil();
    assertThat(cut).isBetween(before.plus(SHORT_TERM), locks.now().plus(SHORT_TERM));

    Optional<SimpleLock> taken = second.lock(task(name, SHORT_TERM));
    long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
    while (taken.isEmpty() && System.nanoTime() < deadline) {
      assertThat(locks.row(name).lockUntil()).as("cortada uma vez só").isEqualTo(cut);
      Thread.sleep(50);
      taken = second.lock(task(name, SHORT_TERM));
    }

    assertThat(taken).isPresent();
    assertThat(locks.row(name).lockedAt()).isBetween(cut, cut.plusSeconds(27));
    assertThat(cuts(name)).isEqualTo(1);
  }

  @Test
  void onlyTheLockOfTheTaskIsCutAndToItsOwnTerm() throws Exception {
    String other = name + "-other";
    locks.until(name, AHEAD);
    locks.until(other, AHEAD);
    Instant untouched = locks.row(other).lockUntil();

    Instant before = locks.now();
    assertThat(second.lock(task(name, TERM))).isEmpty();

    assertThat(locks.row(name).lockUntil()).isBetween(before.plus(TERM), locks.now().plus(TERM));
    assertThat(locks.row(other).lockUntil()).isEqualTo(untouched);

    Duration longer = TERM.multipliedBy(3);
    before = locks.now();
    assertThat(second.lock(task(other, longer))).isEmpty();
    assertThat(locks.row(other).lockUntil())
        .isBetween(before.plus(longer), locks.now().plus(longer));
    assertThat(cuts(name)).isEqualTo(1);
    assertThat(cuts(other)).isEqualTo(1);
  }

  /** Com o relógio da aplicação errado para os dois lados, o corte sai igual. */
  @ParameterizedTest
  @ValueSource(ints = {60, -60})
  void theCutUsesTheDatabaseTime(int days) throws Exception {
    LockProvider wrong =
        SchedulerLocks.jdbc(
            secondPool, new MutableClock(locks.now().plus(Duration.ofDays(days))), registry);
    locks.until(name, AHEAD);

    Instant before = locks.now();
    assertThat(wrong.lock(task(name, TERM))).isEmpty();

    assertThat(locks.row(name).lockUntil()).isBetween(before.plus(TERM), locks.now().plus(TERM));
  }

  /**
   * Relógio atrasado e corrigido para a frente: a trava venceu com o detentor ainda rodando. O
   * corte não mexe nela, a segunda instância entra uma vez, e daí em diante volta a haver uma só.
   */
  @Test
  void aLockThatEndedEarlyLetsTheTaskRunTwiceOnlyOnce() throws Exception {
    SimpleLock running = first.lock(task(name, TERM)).orElseThrow();
    locks.until(name, Duration.ofSeconds(-1));

    Instant before = locks.now();
    Optional<SimpleLock> repeated = second.lock(task(name, TERM));

    assertThat(repeated).as("a repetição única").isPresent();
    assertThat(locks.row(name).lockUntil()).isBetween(before.plus(TERM), locks.now().plus(TERM));
    for (int attempt = 0; attempt < 5; attempt++) {
      assertThat(first.lock(task(name, TERM))).isEmpty();
      assertThat(second.lock(task(name, TERM))).isEmpty();
    }

    // O primeiro detentor termina: ele não solta a trava do segundo
    running.unlock();
    assertThat(first.lock(task(name, TERM))).as("a trava é de quem repetiu").isEmpty();

    repeated.orElseThrow().unlock();
    assertThat(first.lock(task(name, TERM))).isPresent();
    assertThat(second.lock(task(name, TERM))).isEmpty();
    assertThat(cuts(name)).isZero();
  }
}
