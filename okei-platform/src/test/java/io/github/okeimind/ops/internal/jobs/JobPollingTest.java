package io.github.okeimind.ops.internal.jobs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.after;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.context.LifecycleProperties;

class JobPollingTest {

  @Test
  void drainsOnItsOwnThreadAndKeepsGoingAfterAFailure() {
    JobRunner runner = mock(JobRunner.class);
    Queue<String> threads = new ConcurrentLinkedQueue<>();
    AtomicInteger calls = new AtomicInteger();
    doAnswer(
            invocation -> {
              threads.add(Thread.currentThread().getName());
              if (calls.incrementAndGet() == 1) {
                throw new IllegalStateException("first drain fails");
              }
              return null;
            })
        .when(runner)
        .drain(any());
    JobPolling polling = new JobPolling(runner, Duration.ofMillis(10), Duration.ofSeconds(30));

    polling.start();
    try {
      assertThat(polling.isRunning()).isTrue();
      verify(runner, timeout(5000).atLeast(3)).drain(any());
    } finally {
      polling.stop();
    }

    assertThat(polling.isRunning()).isFalse();
    assertThat(threads).allMatch(name -> name.startsWith(JobPolling.THREAD_PREFIX));
  }

  @Test
  void startAndStopAreIdempotent() {
    JobPolling polling =
        new JobPolling(mock(JobRunner.class), Duration.ofSeconds(1), Duration.ofSeconds(30));

    polling.stop();
    polling.start();
    polling.start();
    polling.stop();
    polling.stop();

    assertThat(polling.isRunning()).isFalse();
  }

  /** O job em curso não é interrompido, e a fase do ciclo de vida só segue quando ele acaba. */
  @Test
  void stopWaitsForTheWorkInProgressWithoutInterruptingIt() throws Exception {
    CountDownLatch release = new CountDownLatch(1);
    AtomicBoolean interrupted = new AtomicBoolean();
    CountDownLatch stopped = new CountDownLatch(1);
    JobPolling polling = blockedOn(release, interrupted, Duration.ofSeconds(30));

    polling.stop(stopped::countDown);

    assertThat(polling.isRunning()).isFalse();
    assertThat(stopped.await(200, TimeUnit.MILLISECONDS)).isFalse();
    release.countDown();
    assertThat(stopped.await(10, TimeUnit.SECONDS)).isTrue();
    assertThat(interrupted).isFalse();
  }

  /** O laço em curso vê o pedido antes de o {@code stop} voltar, e não depois do prazo. */
  @Test
  void stopAsksTheLoopInProgressToStop() throws Exception {
    JobRunner runner = mock(JobRunner.class);
    AtomicReference<JobStop> seen = new AtomicReference<>();
    CountDownLatch working = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    CountDownLatch stopped = new CountDownLatch(1);
    doAnswer(
            invocation -> {
              seen.set(invocation.getArgument(0));
              working.countDown();
              return release.await(30, TimeUnit.SECONDS);
            })
        .when(runner)
        .drain(any());
    JobPolling polling = new JobPolling(runner, Duration.ofMillis(10), Duration.ofSeconds(30));
    polling.start();
    try {
      assertThat(working.await(10, TimeUnit.SECONDS)).isTrue();
      assertThat(seen.get().requested()).isFalse();

      polling.stop(stopped::countDown);

      assertThat(seen.get().requested()).isTrue();
    } finally {
      release.countDown();
    }
    assertThat(stopped.await(10, TimeUnit.SECONDS)).isTrue();
  }

  @Test
  void theWorkThatPassesTheDeadlineIsInterruptedAndTheShutdownGoesOn() throws Exception {
    CountDownLatch release = new CountDownLatch(1);
    AtomicBoolean interrupted = new AtomicBoolean();
    CountDownLatch stopped = new CountDownLatch(1);
    JobPolling polling = blockedOn(release, interrupted, Duration.ofMillis(200));

    polling.stop(stopped::countDown);

    assertThat(stopped.await(10, TimeUnit.SECONDS)).isTrue();
    await(interrupted);
  }

  /** A devolução vem depois do laço: antes, o job que ainda cabe no prazo não começaria. */
  @Test
  void theJobsThatDidNotStartAreReleasedOnlyAfterTheLoopEnds() throws Exception {
    JobRunner runner = mock(JobRunner.class);
    CountDownLatch working = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    CountDownLatch stopped = new CountDownLatch(1);
    doAnswer(
            invocation -> {
              working.countDown();
              return release.await(30, TimeUnit.SECONDS);
            })
        .when(runner)
        .drain(any());
    JobPolling polling = new JobPolling(runner, Duration.ofMillis(10), Duration.ofSeconds(30));
    polling.start();
    try {
      assertThat(working.await(10, TimeUnit.SECONDS)).isTrue();
      polling.stop(stopped::countDown);
      verify(runner, after(300).never()).releaseNotStarted(any());
    } finally {
      release.countDown();
    }
    assertThat(stopped.await(10, TimeUnit.SECONDS)).isTrue();

    verify(runner).releaseNotStarted(any());
  }

  /** O job que passa do prazo não impede a devolução dos que nem começaram. */
  @Test
  void theJobsThatDidNotStartAreReleasedWhenTheDeadlineEnds() throws Exception {
    JobRunner runner = mock(JobRunner.class);
    CountDownLatch working = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    doAnswer(
            invocation -> {
              working.countDown();
              awaitIgnoringInterruption(release);
              return null;
            })
        .when(runner)
        .drain(any());
    JobPolling polling = new JobPolling(runner, Duration.ofMillis(10), Duration.ofMillis(200));
    polling.start();
    try {
      assertThat(working.await(10, TimeUnit.SECONDS)).isTrue();
      polling.stop();
      verify(runner).releaseNotStarted(any());
    } finally {
      release.countDown();
    }
  }

  private static void awaitIgnoringInterruption(CountDownLatch latch) {
    while (true) {
      try {
        latch.await(30, TimeUnit.SECONDS);
        return;
      } catch (InterruptedException e) {
        // O tratador de teste não atende à interrupção.
      }
    }
  }

  @Test
  void theDeadlineIsTheOneOfTheLifecyclePhase() {
    LifecycleProperties lifecycle = new LifecycleProperties();
    lifecycle.setTimeoutPerShutdownPhase(Duration.ofSeconds(47));
    JobProperties properties = mock(JobProperties.class);
    when(properties.pollInterval()).thenReturn(Duration.ofSeconds(1));

    JobPolling polling =
        new JobsBackgroundAutoConfiguration()
            .jobPolling(mock(JobRunner.class), properties, lifecycle);

    assertThat(polling.stopDeadline()).isEqualTo(Duration.ofSeconds(47));
  }

  /** O contexto pode parar e voltar: cada partida tem um pedido de parada novo. */
  @Test
  void theLoopWorksAgainAfterARestart() {
    JobRunner runner = mock(JobRunner.class);
    List<Boolean> requested = new CopyOnWriteArrayList<>();
    doAnswer(invocation -> requested.add(invocation.<JobStop>getArgument(0).requested()))
        .when(runner)
        .drain(any());
    JobPolling polling = new JobPolling(runner, Duration.ofMillis(10), Duration.ofSeconds(30));
    polling.start();
    verify(runner, timeout(5000).atLeast(1)).drain(any());
    polling.stop();
    clearInvocations(runner);
    requested.clear();

    polling.start();
    try {
      verify(runner, timeout(5000).atLeast(1)).drain(any());
    } finally {
      polling.stop();
    }

    assertThat(requested.getFirst()).isFalse();
  }

  private static JobPolling blockedOn(
      CountDownLatch release, AtomicBoolean interrupted, Duration deadline) throws Exception {
    JobRunner runner = mock(JobRunner.class);
    CountDownLatch working = new CountDownLatch(1);
    doAnswer(
            invocation -> {
              working.countDown();
              try {
                release.await(30, TimeUnit.SECONDS);
              } catch (InterruptedException e) {
                interrupted.set(true);
              }
              return null;
            })
        .when(runner)
        .drain(any());
    JobPolling polling = new JobPolling(runner, Duration.ofMillis(10), deadline);
    polling.start();
    assertThat(working.await(10, TimeUnit.SECONDS)).isTrue();
    return polling;
  }

  private static void await(AtomicBoolean flag) throws InterruptedException {
    long giveUp = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (!flag.get() && System.nanoTime() < giveUp) {
      Thread.sleep(10);
    }
    assertThat(flag).isTrue();
  }
}
