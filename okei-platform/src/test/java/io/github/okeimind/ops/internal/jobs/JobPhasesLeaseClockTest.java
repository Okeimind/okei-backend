package io.github.okeimind.ops.internal.jobs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;

/**
 * O tempo que a reivindicação gastou no banco conta como lease já usado: o relógio monotônico é
 * lido antes dela. Lido depois, uma reivindicação lenta deixaria a chamada externa sair com o job
 * já livre para outro worker.
 */
class JobPhasesLeaseClockTest {

  private static final Duration LEASE = Duration.ofMinutes(1);

  /** Começa num valor qualquer, perto de estourar: só a diferença entre duas leituras conta. */
  private final AtomicLong nanos = new AtomicLong(Long.MAX_VALUE - 1_000);

  private final PhasedRuns runs = new PhasedRuns();

  /** A reivindicação demora mais que o lease, por um nanossegundo, ou exatamente o lease. */
  @ParameterizedTest
  @ValueSource(longs = {1, 0})
  void claimThatUsesUpTheLeaseNeverReachesTheCall(long beyond) {
    runs.claimOnce(() -> nanos.addAndGet(LEASE.toNanos() + beyond));
    Logger logger = (Logger) LoggerFactory.getLogger(JobRunner.class);
    ListAppender<ILoggingEvent> logged = new ListAppender<>();
    logged.start();
    logger.addAppender(logged);
    try {
      assertThat(runs.runner(LEASE, nanos::get).runOnce(PhasedRuns.TYPE)).isEqualTo(1);
    } finally {
      logger.detachAppender(logged);
    }

    assertThat(runs.phases).containsExactly("prepare");
    verify(runs.store, never()).complete(any(), any());
    verify(runs.store, never()).reschedule(any(), any(), any());
    verify(runs.store, never()).fail(any(), any(), any());
    assertThat(logged.list)
        .singleElement()
        .satisfies(event -> {
          assertThat(event.getFormattedMessage())
              .isEqualTo(
                  "job "
                      + runs.job
                      + " of type "
                      + PhasedRuns.TYPE
                      + " lost its lease before finishing");
          assertThat(event.getThrowableProxy()).isNull();
        });
  }

  @Test
  void claimShorterThanTheLeaseReachesTheCall() {
    runs.claimOnce(() -> nanos.addAndGet(LEASE.toNanos() - 1));

    runs.runner(LEASE, nanos::get).runOnce(PhasedRuns.TYPE);

    assertThat(runs.phases).containsExactly("prepare", "call", "apply");
    verify(runs.store).complete(any(), any());
  }
}
