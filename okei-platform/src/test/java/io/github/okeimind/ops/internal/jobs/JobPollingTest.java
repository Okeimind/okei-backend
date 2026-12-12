package io.github.okeimind.ops.internal.jobs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;

import java.time.Duration;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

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
        .drain();
    JobPolling polling = new JobPolling(runner, Duration.ofMillis(10));

    polling.start();
    try {
      assertThat(polling.isRunning()).isTrue();
      verify(runner, timeout(5000).atLeast(3)).drain();
    } finally {
      polling.stop();
    }

    assertThat(polling.isRunning()).isFalse();
    assertThat(threads).allMatch(name -> name.startsWith(JobPolling.THREAD_PREFIX));
  }

  @Test
  void startAndStopAreIdempotent() {
    JobPolling polling = new JobPolling(mock(JobRunner.class), Duration.ofSeconds(1));

    polling.stop();
    polling.start();
    polling.start();
    polling.stop();
    polling.stop();

    assertThat(polling.isRunning()).isFalse();
  }
}
