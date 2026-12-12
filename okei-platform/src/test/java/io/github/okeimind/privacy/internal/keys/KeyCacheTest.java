package io.github.okeimind.privacy.internal.keys;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.privacy.TestMasterKeys;
import io.github.okeimind.shared.MutableClock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Cache de 60 s contados da gravação pelo relógio simulado, com o início em segundo inteiro, em
 * {@code .500} e em microssegundos. Cada teste põe o relógio no ponto em que o controle é a única
 * coisa que protege, e confere os zeros no próprio array guardado pelo cache.
 */
class KeyCacheTest {

  private static final Duration JUST_BEFORE = Duration.ofSeconds(60).minusMillis(1);

  private static MutableClock clockAt(String start) {
    return new MutableClock(Instant.parse(start), ZoneOffset.UTC);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {"2026-12-12T10:00:00Z", "2026-12-12T10:00:00.500Z", "2026-12-12T10:00:00.123456Z"})
  void entryIsValidAt59999MillisecondsAndGoneAtSixtySecondsAndZeroed(String start) {
    MutableClock clock = clockAt(start);
    KeyCache<UUID> cache = new KeyCache<>(clock);
    UUID keyRef = UUID.randomUUID();
    byte[] stored = TestMasterKeys.randomBytes(32);
    byte[] expected = stored.clone();
    cache.put(keyRef, stored);

    clock.advance(JUST_BEFORE);
    assertThat(cache.get(keyRef))
        .hasValueSatisfying(value -> assertThat(value).isEqualTo(expected));

    clock.advance(Duration.ofMillis(1));
    assertThat(cache.get(keyRef)).isEmpty();
    assertThat(stored).containsOnly(0);
    assertThat(cache.size()).isZero();
  }

  @ParameterizedTest
  @ValueSource(
      strings = {"2026-12-12T10:00:00Z", "2026-12-12T10:00:00.500Z", "2026-12-12T10:00:00.000001Z"})
  void readsEveryElevenSecondsDoNotExtendTheValidity(String start) {
    MutableClock clock = clockAt(start);
    KeyCache<UUID> cache = new KeyCache<>(clock);
    UUID keyRef = UUID.randomUUID();
    cache.put(keyRef, TestMasterKeys.randomBytes(32));

    for (int read = 1; read <= 5; read++) {
      clock.advance(Duration.ofSeconds(11));
      assertThat(cache.get(keyRef)).as("leitura em %d s", read * 11).isPresent();
    }
    clock.advance(Duration.ofSeconds(5).minusMillis(1));
    assertThat(cache.get(keyRef)).as("59,999 s").isPresent();
    clock.advance(Duration.ofMillis(1));
    assertThat(cache.get(keyRef)).as("60 s").isEmpty();
  }

  /** Varredura: a entrada sai e é zerada no vencimento sem ninguém pedir o mesmo key_ref. */
  @ParameterizedTest
  @ValueSource(
      strings = {"2026-12-12T10:00:00Z", "2026-12-12T10:00:00.500Z", "2026-12-12T10:00:00.123456Z"})
  void sweepRemovesAndZeroesExpiredEntriesWithoutAnyRead(String start) {
    MutableClock clock = clockAt(start);
    KeyCache<UUID> cache = new KeyCache<>(clock);
    UUID expiring = UUID.randomUUID();
    UUID fresh = UUID.randomUUID();
    byte[] expiringValue = TestMasterKeys.randomBytes(32);
    byte[] freshValue = TestMasterKeys.randomBytes(32);
    cache.put(expiring, expiringValue);
    clock.advance(Duration.ofSeconds(30));
    cache.put(fresh, freshValue);

    clock.advance(Duration.ofSeconds(30).minusMillis(1));
    assertThat(cache.sweep()).isZero();
    assertThat(expiringValue).isNotEqualTo(new byte[32]);

    clock.advance(Duration.ofMillis(1));
    assertThat(cache.sweep()).isEqualTo(1);
    assertThat(expiringValue).containsOnly(0);
    assertThat(freshValue).isNotEqualTo(new byte[32]);
    assertThat(cache.size()).isEqualTo(1);
  }

  @ParameterizedTest
  @ValueSource(strings = {"2026-12-12T10:00:00Z", "2026-12-12T10:00:00.500Z"})
  void removeTakesTheEntryOutAndZeroesItBeforeItExpires(String start) {
    MutableClock clock = clockAt(start);
    KeyCache<UUID> cache = new KeyCache<>(clock);
    UUID keyRef = UUID.randomUUID();
    byte[] stored = TestMasterKeys.randomBytes(32);
    cache.put(keyRef, stored);
    clock.advance(Duration.ofSeconds(1));

    cache.remove(keyRef);

    assertThat(cache.get(keyRef)).isEmpty();
    assertThat(stored).containsOnly(0);
    assertThat(cache.size()).isZero();
  }

  @ParameterizedTest
  @ValueSource(strings = {"2026-12-12T10:00:00Z", "2026-12-12T10:00:00.123456Z"})
  void replacedEntryAndClearZeroTheStoredArrays(String start) {
    KeyCache<UUID> cache = new KeyCache<>(clockAt(start));
    UUID keyRef = UUID.randomUUID();
    byte[] first = TestMasterKeys.randomBytes(32);
    byte[] second = TestMasterKeys.randomBytes(32);
    byte[] other = TestMasterKeys.randomBytes(32);
    cache.put(keyRef, first);
    cache.put(keyRef, second);
    cache.put(UUID.randomUUID(), other);

    assertThat(first).containsOnly(0);
    assertThat(second).isNotEqualTo(new byte[32]);

    cache.clear();
    assertThat(second).containsOnly(0);
    assertThat(other).containsOnly(0);
    assertThat(cache.size()).isZero();
  }

  @ParameterizedTest
  @ValueSource(strings = {"2026-12-12T10:00:00Z"})
  void readsReturnCopiesAndToStringShowsNoBytes(String start) {
    KeyCache<UUID> cache = new KeyCache<>(clockAt(start));
    UUID keyRef = UUID.randomUUID();
    byte[] stored = TestMasterKeys.randomBytes(32);
    cache.put(keyRef, stored);

    byte[] read = cache.get(keyRef).orElseThrow();
    read[0] ^= 1;

    assertThat(cache.get(keyRef).orElseThrow()).isEqualTo(stored);
    assertThat(cache.toString()).isEqualTo("KeyCache[1 entries]");
  }
}
