package io.github.okeimind.api.ratelimit;

import io.github.bucket4j.TimeMeter;
import io.github.okeimind.api.internal.ratelimit.LocalBuckets;
import java.util.Objects;

/**
 * Monta o limitador de cada classe sobre o armazenamento comum. Cada chamada cria um mapa de baldes
 * locais novo, com o teto da classe: encher uma classe não tira lugar de outra.
 */
final class ClassLimiters {

  private final LimiterStore store;
  private final RateLimitSignals signals;
  private final TimeMeter clock;

  ClassLimiters(LimiterStore store, RateLimitSignals signals, TimeMeter clock) {
    this.store = Objects.requireNonNull(store, "store");
    this.signals = Objects.requireNonNull(signals, "signals");
    this.clock = Objects.requireNonNull(clock, "clock");
  }

  /** O limitador da classe, com no máximo {@code localMaxKeys} chaves no mapa local dela. */
  ClassLimiter of(BucketClass bucketClass, int localMaxKeys) {
    return new ClassLimiter(bucketClass, store, new LocalBuckets(localMaxKeys, clock), signals);
  }
}
