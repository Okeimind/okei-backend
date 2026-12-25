package io.github.okeimind.ops.internal.jobs;

import java.time.Duration;
import java.util.function.LongSupplier;

/** Laço da fila com o relógio da parada escolhido pelo teste. */
public final class JobLoops {

  private JobLoops() {}

  public static JobPolling polling(
      JobRunner runner, Duration pollInterval, Duration stopDeadline, LongSupplier nanoTime) {
    return new JobPolling(runner, pollInterval, stopDeadline, nanoTime);
  }
}
