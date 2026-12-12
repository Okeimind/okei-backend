package io.github.okeimind.spikes.s2.keystore;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.spikes.s2.SimulatedClock;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;

/** Validade do cache pelo relógio simulado, contada da gravação. */
class TtlCacheTest {

  @Test
  void entryIsValidBeforeSixtySecondsAndGoneAtSixty() {
    SimulatedClock clock = new SimulatedClock(Instant.parse("2026-12-12T10:00:00Z"));
    TtlCache<String, String> cache = new TtlCache<>(clock, Duration.ofSeconds(60));
    cache.put("a", "value");

    clock.advance(Duration.ofSeconds(59).plusMillis(999));
    assertThat(cache.get("a")).contains("value");

    clock.advance(Duration.ofMillis(1));
    assertThat(cache.get("a")).isEmpty();
  }

  @Test
  void readingDoesNotExtendTheValidity() {
    SimulatedClock clock = new SimulatedClock(Instant.parse("2026-12-12T10:00:00Z"));
    TtlCache<String, String> cache = new TtlCache<>(clock, Duration.ofSeconds(60));
    cache.put("a", "value");
    for (int i = 0; i < 5; i++) {
      clock.advance(Duration.ofSeconds(11));
      assertThat(cache.get("a")).contains("value");
    }
    clock.advance(Duration.ofSeconds(5));
    assertThat(cache.get("a")).isEmpty();
  }

  @Test
  void evictRemovesAtOnce() {
    SimulatedClock clock = new SimulatedClock(Instant.parse("2026-12-12T10:00:00Z"));
    TtlCache<String, String> cache = new TtlCache<>(clock, Duration.ofSeconds(60));
    cache.put("a", "value");
    cache.evict("a");
    assertThat(cache.get("a")).isEmpty();
  }
}
