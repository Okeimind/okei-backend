package io.github.okeimind.shared;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.event.ApplicationReadyEvent;

/** A repetição da rodada da subida até haver uma conclusão nova, com a linha em memória. */
class ControlStartupRetryTest {

  private static final Duration DAY = Duration.ofDays(1);
  private static final Duration SHORT = Duration.ofMillis(50);

  /** Várias vezes o intervalo curto: o bastante para uma repetição indevida aparecer. */
  private static final Duration LONG_ENOUGH = Duration.ofMillis(500);

  /** O instante conhecido que cada rodada recebeu; a época no lugar do nulo. */
  private final List<Instant> rounds = new CopyOnWriteArrayList<>();

  private @Nullable ControlStartupRun startup;

  @AfterEach
  void stop() {
    if (startup != null) {
      startup.destroy();
    }
  }

  private ControlStartupRun start(FakeControlRuns runs, Duration retry, Runnable round) {
    ControlStartupRun created =
        new ControlStartupRun(
            runs.runs(),
            ControlRuns.Control.DESTRUCTION_VERIFIER,
            List.of(ControlRuns.ALL),
            () -> DAY,
            retry,
            (environment, known) -> {
              rounds.add(known == null ? Instant.EPOCH : known);
              round.run();
            });
    startup = created;
    created.onApplicationEvent(mock(ApplicationReadyEvent.class));
    return created;
  }

  private static void await(Callable<Boolean> condition) throws Exception {
    long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
    while (!condition.call()) {
      assertThat(System.nanoTime()).as("condição não atendida em 30 s").isLessThan(deadline);
      Thread.sleep(5);
    }
  }

  private static boolean waiting(ControlStartupRun startup) {
    return startup.untilRetry(ControlRuns.ALL).isPresent();
  }

  @Test
  void aRunWithoutANewConclusionIsRepeatedUntilOneAndThenStops() throws Exception {
    FakeControlRuns runs = FakeControlRuns.concluded(4, Duration.ofHours(26));

    ControlStartupRun started =
        start(
            runs,
            SHORT,
            () -> {
              if (rounds.size() == 3) {
                runs.conclude();
              }
            });

    await(() -> runs.count() == 5 && !waiting(started));
    Thread.sleep(LONG_ENOUGH);
    assertThat(rounds)
        .as("a conclusão que motivou a rodada, em todas as tentativas")
        .hasSize(3)
        .containsOnly(FakeControlRuns.at(4));
    assertThat(waiting(started)).isFalse();
  }

  @Test
  void aRunThatThrowsIsRepeatedToo() throws Exception {
    start(
        FakeControlRuns.empty(),
        SHORT,
        () -> {
          throw new IllegalStateException("failed");
        });

    await(() -> rounds.size() >= 3);
  }

  @Test
  void theRepetitionWaitsForTheConfiguredInterval() throws Exception {
    ControlStartupRun started =
        start(FakeControlRuns.empty(), ControlStartupRun.DEFAULT_RETRY_INTERVAL, () -> {});

    await(() -> waiting(started));

    assertThat(started.untilRetry(ControlRuns.ALL).orElseThrow())
        .isBetween(Duration.ofMinutes(14), Duration.ofMinutes(15));
    assertThat(rounds).hasSize(1);
  }

  /** O agendamento normal concluiu enquanto a repetição esperava: ela para sem rodar. */
  @Test
  void aConclusionByAnotherPathStopsTheRepetitionWithoutRunning() throws Exception {
    FakeControlRuns runs = FakeControlRuns.empty();
    ControlStartupRun started = start(runs, Duration.ofSeconds(1), () -> {});
    await(() -> waiting(started));

    runs.conclude();

    await(() -> !waiting(started));
    Thread.sleep(LONG_ENOUGH);
    assertThat(waiting(started)).isFalse();
    assertThat(rounds).hasSize(1);
  }

  /** Vale também para a primeira rodada, que espera o que falta do intervalo. */
  @Test
  void aConclusionBeforeTheFirstRunMakesItUnnecessary() throws Exception {
    FakeControlRuns runs = FakeControlRuns.concluded(1, DAY.minusSeconds(1));
    ControlStartupRun started = start(runs, SHORT, () -> {});
    await(() -> started.untilFirstRun(ControlRuns.ALL).isPresent());

    runs.conclude();

    await(() -> started.firstRunFinished(ControlRuns.ALL));
    Thread.sleep(LONG_ENOUGH);
    assertThat(rounds).isEmpty();
  }

  /** Sem a leitura inicial, uma conclusão antiga passaria por nova, e o vencido não rodaria. */
  @Test
  void withTheDatabaseDownTheFirstReadIsRepeatedAndThenTheOverdueControlRuns() throws Exception {
    FakeControlRuns runs = FakeControlRuns.concluded(7, Duration.ofHours(26));
    runs.down(true);
    ControlStartupRun started = start(runs, SHORT, runs::conclude);
    await(() -> waiting(started));
    Thread.sleep(LONG_ENOUGH);
    assertThat(rounds).isEmpty();
    assertThat(started.untilFirstRun(ControlRuns.ALL)).isEmpty();

    runs.down(false);

    await(() -> runs.count() == 8 && !waiting(started));
    assertThat(rounds).containsExactly(FakeControlRuns.at(7));
  }

  /** A leitura que confere a conclusão falha: na dúvida, tenta de novo. */
  @Test
  void aFailedReadAfterTheRunDoesNotCountAsAConclusion() throws Exception {
    FakeControlRuns runs = FakeControlRuns.empty();
    ControlStartupRun started = start(runs, SHORT, () -> runs.down(true));
    await(() -> rounds.size() >= 2);

    runs.conclude();
    runs.down(false);

    await(() -> !waiting(started) || rounds.size() > 100);
    assertThat(rounds).hasSizeLessThanOrEqualTo(100);
  }

  @Test
  void theShutdownInterruptsTheRunAndSchedulesNoRepetition() throws Exception {
    CountDownLatch running = new CountDownLatch(1);
    ControlStartupRun started =
        start(
            FakeControlRuns.empty(),
            SHORT,
            () -> {
              running.countDown();
              try {
                Thread.sleep(Duration.ofMinutes(2));
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              }
            });
    assertThat(running.await(30, TimeUnit.SECONDS)).isTrue();

    started.destroy();

    Thread.sleep(LONG_ENOUGH);
    assertThat(rounds).hasSize(1);
    assertThat(waiting(started)).isFalse();
  }
}
