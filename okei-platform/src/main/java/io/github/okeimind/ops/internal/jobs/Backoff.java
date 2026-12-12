package io.github.okeimind.ops.internal.jobs;

import java.time.Duration;
import java.util.Objects;
import java.util.function.DoubleSupplier;

/**
 * Espera antes da próxima tentativa: exponencial a partir da base, com teto e jitter. Depois da
 * falha {@code n}, a espera é {@code min(teto, base * 2^(n-1))}, reduzida por uma fração sorteada
 * entre 0 e {@code jitter}.
 */
public final class Backoff {

  private static final int MAX_SHIFT = 30;

  private final Duration base;
  private final Duration max;
  private final double jitter;
  private final DoubleSupplier random;

  /**
   * @param random fonte de valores em {@code [0, 1)}
   */
  public Backoff(Duration base, Duration max, double jitter, DoubleSupplier random) {
    this.base = Objects.requireNonNull(base, "base");
    this.max = Objects.requireNonNull(max, "max");
    this.jitter = jitter;
    this.random = Objects.requireNonNull(random, "random");
  }

  /** Espera depois da falha da tentativa {@code attempt}, contada a partir de 1. */
  public Duration after(int attempt) {
    if (attempt < 1) {
      throw new IllegalArgumentException("attempt starts at 1");
    }
    Duration exponential = base.multipliedBy(1L << Math.min(attempt - 1, MAX_SHIFT));
    Duration capped = exponential.compareTo(max) > 0 ? max : exponential;
    long millis = capped.toMillis();
    long reduction = (long) (millis * jitter * random.getAsDouble());
    return Duration.ofMillis(millis - reduction);
  }
}
