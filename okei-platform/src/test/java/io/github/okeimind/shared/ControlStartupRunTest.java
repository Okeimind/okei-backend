package io.github.okeimind.shared;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.LockSupport;
import java.util.stream.Collectors;
import javax.sql.DataSource;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.context.event.ApplicationReadyEvent;

/** O tempo que falta para a primeira rodada, com o decorrido já medido pelo banco. */
class ControlStartupRunTest {

  private static final Instant ANY = Instant.parse("2026-12-24T03:00:00Z");

  @Test
  void withoutAConclusionTheFirstRunIsNow() {
    assertThat(ControlStartupRun.remaining(Optional.empty(), Duration.ofDays(1)))
        .isEqualTo(Duration.ZERO);
  }

  @ParameterizedTest
  @CsvSource({
    "PT1H, PT23H",
    "PT20H, PT4H",
    "PT23H59M59.999S, PT0.001S",
    "PT24H, PT0S",
    "PT26H, PT0S",
    "PT720H, PT0S",
    // Até 1 minuto no futuro vale agora; além disso o instante está errado e conta como vencido
    "PT-1M, PT24H",
    "PT-1M-0.001S, PT0S",
    "PT-720H, PT0S"
  })
  void theFirstRunWaitsForTheRestOfTheIntervalAndNeverANegativeTime(
      Duration elapsed, Duration expected) {
    assertThat(
            ControlStartupRun.remaining(
                Optional.of(new ControlRuns.Conclusion(ANY, elapsed)), Duration.ofDays(1)))
        .isEqualTo(expected);
  }

  /** Uma rodada que já começou, e que a interrupção não termina na hora. */
  private static final class SlowRound implements ControlStartupRun.Round {

    private final CountDownLatch started = new CountDownLatch(1);
    private final AtomicBoolean interrupted = new AtomicBoolean();
    private final AtomicBoolean finished = new AtomicBoolean();
    private final Duration afterTheInterruption;

    SlowRound(Duration afterTheInterruption) {
      this.afterTheInterruption = afterTheInterruption;
    }

    @Override
    public void run(String environment, @Nullable Instant known) {
      started.countDown();
      try {
        Thread.sleep(Duration.ofMinutes(2));
      } catch (InterruptedException e) {
        interrupted.set(true);
        long end = System.nanoTime() + afterTheInterruption.toNanos();
        while (System.nanoTime() < end) {
          LockSupport.parkNanos(end - System.nanoTime());
        }
      }
      finished.set(true);
    }
  }

  private static ControlStartupRun running(SlowRound round) throws Exception {
    DataSource down = mock(DataSource.class);
    when(down.getConnection()).thenThrow(new SQLException("down", "08001"));
    ControlStartupRun startup =
        new ControlStartupRun(
            new ControlRuns(down, Clock.systemUTC()),
            ControlRuns.Control.DESTRUCTION_VERIFIER,
            List.of(ControlRuns.ALL),
            () -> Duration.ofDays(1),
            round);
    startup.onApplicationEvent(mock(ApplicationReadyEvent.class));
    assertThat(round.started.await(30, TimeUnit.SECONDS)).isTrue();
    return startup;
  }

  @Test
  void destroyingInterruptsTheRunAndWaitsForItsEnd() throws Exception {
    SlowRound round = new SlowRound(Duration.ofSeconds(1));
    ControlStartupRun startup = running(round);
    assertThat(startup.isRunning()).isTrue();

    startup.destroy();

    assertThat(round.interrupted).isTrue();
    assertThat(round.finished).isTrue();
    assertThat(startup.isRunning()).isFalse();
  }

  /** O prazo conta da parada: dois controles que não respondem não somam os prazos deles. */
  @Test
  void runsThatIgnoreTheInterruptionHoldTheShutdownForOneTermOnly() throws Exception {
    ControlStartupRun first = running(new SlowRound(Duration.ofSeconds(40)));
    ControlStartupRun second = running(new SlowRound(Duration.ofSeconds(40)));

    long began = System.nanoTime();
    first.stop();
    second.stop();
    assertThat(Duration.ofNanos(System.nanoTime() - began)).isLessThan(Duration.ofSeconds(5));
    first.destroy();
    second.destroy();

    assertThat(Duration.ofNanos(System.nanoTime() - began))
        .isBetween(ControlStartupRun.SHUTDOWN_WAIT, Duration.ofSeconds(15));
  }

  /** Threads vivas da rodada da subida; as de outros testes podem ainda não ter acabado. */
  private static Set<Thread> startupThreads() {
    return Thread.getAllStackTraces().keySet().stream()
        .filter(thread -> thread.getName().startsWith(ControlStartupRun.THREAD_PREFIX))
        .collect(Collectors.toSet());
  }

  /**
   * O aviso de aplicação pronta que chega depois da parada não abre thread nem roda o controle. A
   * segunda parte mostra que a busca acharia a thread de um controle que não parou.
   */
  @Test
  void aStoppedControlDoesNotStart() throws Exception {
    AtomicBoolean ran = new AtomicBoolean();
    ControlStartupRun stopped =
        new ControlStartupRun(
            new ControlRuns(mock(DataSource.class), Clock.systemUTC()),
            ControlRuns.Control.DESTRUCTION_VERIFIER,
            List.of(ControlRuns.ALL),
            () -> Duration.ofDays(1),
            (environment, known) -> ran.set(true));
    stopped.destroy();
    Set<Thread> before = startupThreads();

    stopped.onApplicationEvent(mock(ApplicationReadyEvent.class));

    assertThat(startupThreads()).isSubsetOf(before);
    assertThat(ran).isFalse();

    ControlStartupRun alive = running(new SlowRound(Duration.ZERO));
    try {
      assertThat(startupThreads()).filteredOn(thread -> !before.contains(thread)).hasSize(1);
    } finally {
      alive.destroy();
    }
  }
}
