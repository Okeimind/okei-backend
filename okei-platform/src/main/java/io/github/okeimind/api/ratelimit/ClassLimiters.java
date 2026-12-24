package io.github.okeimind.api.ratelimit;

import io.github.bucket4j.TimeMeter;
import io.github.okeimind.api.internal.ratelimit.BucketAdmission;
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

  /**
   * O limitador de uma classe com teto de linhas na tabela: a chave que {@code admission} recusa
   * gasta do balde {@code overflowKey}.
   */
  ClassLimiter of(
      BucketClass bucketClass, int localMaxKeys, BucketAdmission admission, byte[] overflowKey) {
    return new ClassLimiter(
        bucketClass, store, new LocalBuckets(localMaxKeys, clock), signals, admission, overflowKey);
  }

  /** O limitador da classe, com no máximo {@code localMaxKeys} chaves no mapa local dela. */
  ClassLimiter of(BucketClass bucketClass, int localMaxKeys) {
    return of(bucketClass, localMaxKeys, BucketAdmission.ANY, new byte[0]);
  }
}
