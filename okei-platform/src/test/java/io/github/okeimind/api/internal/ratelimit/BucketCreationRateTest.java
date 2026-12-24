package io.github.okeimind.api.internal.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.shared.MutableClock;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * Teto de linhas novas por minuto: a chave nova para nele, também com chamadas simultâneas; a que
 * já tem linha passa e não conta; e o lugar volta quando a criação completa um minuto, sem folga na
 * virada do minuto do relógio.
 */
class BucketCreationRateTest {

  private final MutableClock clock =
      new MutableClock(Instant.parse("2026-12-23T10:00:30Z"), ZoneOffset.UTC);
  private final Set<Integer> rows = ConcurrentHashMap.newKeySet();

  @Test
  void newKeysStopAtTheCeilingAndKnownKeysKeepPassing() {
    BucketCreationRate rate = rate(3);

    assertThat(createUpTo(rate, 0, 1_000)).isEqualTo(3);

    for (int i = 0; i < 100; i++) {
      assertThat(rate.admits(key(i % 3))).isTrue();
    }
    assertThat(rate.admits(key(2_000))).isFalse();
    assertThat(rows).hasSize(3);
  }

  /** Quem já tem linha não gasta o lugar das chaves novas. */
  @Test
  void knownKeysDoNotCount() {
    BucketCreationRate rate = rate(3);
    rows.add(500);

    for (int i = 0; i < 100; i++) {
      assertThat(rate.admits(key(500))).isTrue();
    }

    assertThat(createUpTo(rate, 0, 10)).isEqualTo(3);
  }

  /** Cada lugar volta 60 segundos depois da criação que o ocupou, e nem um instante antes. */
  @Test
  void roomReturnsAMinuteAfterEachCreation() {
    BucketCreationRate rate = rate(3);
    assertThat(createUpTo(rate, 0, 1)).isEqualTo(1);
    clock.advance(Duration.ofSeconds(20));
    assertThat(createUpTo(rate, 10, 20)).isEqualTo(2);

    // Às 10:01:00 o minuto do relógio vira, e o teto continua ocupado.
    clock.advance(Duration.ofSeconds(10));
    assertThat(createUpTo(rate, 20, 30)).isZero();

    clock.advance(Duration.ofSeconds(30).minusNanos(1));
    assertThat(createUpTo(rate, 30, 40)).isZero();
    clock.advance(Duration.ofNanos(1));
    assertThat(createUpTo(rate, 40, 50)).isEqualTo(1);

    clock.advance(Duration.ofSeconds(20));
    assertThat(createUpTo(rate, 50, 60)).isEqualTo(2);
  }

  @Test
  void simultaneousNewKeysNeverPassTheCeiling() throws Exception {
    BucketCreationRate rate = rate(50);
    ExecutorService callers = Executors.newFixedThreadPool(8);
    try {
      List<Future<Integer>> created = new ArrayList<>();
      for (int thread = 0; thread < 8; thread++) {
        int from = thread * 1_000;
        created.add(callers.submit(() -> createUpTo(rate, from, from + 200)));
      }
      int total = 0;
      for (Future<Integer> each : created) {
        total += each.get(30, TimeUnit.SECONDS);
      }
      assertThat(total).isEqualTo(50);
    } finally {
      callers.shutdownNow();
    }
  }

  /**
   * Duas criações nunca estão na conta ao mesmo tempo. Quem lê o relógio espera por outra leitura
   * simultânea, que só acontece sem a trava; com ela, a espera termina sozinha.
   */
  @Test
  void onlyOneCreationIsCountedAtATime() throws Exception {
    CountDownLatch bothInside = new CountDownLatch(2);
    AtomicInteger inside = new AtomicInteger();
    AtomicInteger mostInside = new AtomicInteger();
    InstantSource meeting =
        () -> {
          mostInside.accumulateAndGet(inside.incrementAndGet(), Math::max);
          bothInside.countDown();
          try {
            bothInside.await(1, TimeUnit.SECONDS);
          } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
          }
          inside.decrementAndGet();
          return clock.instant();
        };
    BucketCreationRate rate =
        new BucketCreationRate(key -> false, 1, meeting.withZone(ZoneOffset.UTC));
    ExecutorService callers = Executors.newFixedThreadPool(2);
    try {
      Future<Boolean> first = callers.submit(() -> rate.admits(key(1)));
      Future<Boolean> second = callers.submit(() -> rate.admits(key(2)));

      assertThat(List.of(first.get(30, TimeUnit.SECONDS), second.get(30, TimeUnit.SECONDS)))
          .containsExactlyInAnyOrder(true, false);
      assertThat(mostInside).hasValue(1);
    } finally {
      callers.shutdownNow();
    }
  }

  @Test
  void ceilingBelowOneIsRefused() {
    assertThatThrownBy(() -> rate(0))
        .hasMessage("rate limit new buckets per minute must be at least 1");
  }

  private BucketCreationRate rate(int maxPerMinute) {
    return new BucketCreationRate(key -> rows.contains(number(key)), maxPerMinute, clock);
  }

  /** Cria a linha de cada chave aceita, como o consumo faz, e diz quantas passaram. */
  private int createUpTo(BucketCreationRate rate, int from, int to) {
    int admitted = 0;
    for (int i = from; i < to; i++) {
      if (rate.admits(key(i))) {
        rows.add(i);
        admitted++;
      }
    }
    return admitted;
  }

  private static byte[] key(int i) {
    byte[] key = new byte[32];
    key[0] = (byte) (i >> 8);
    key[1] = (byte) i;
    return key;
  }

  private static int number(byte[] key) {
    return (key[0] & 0xFF) << 8 | key[1] & 0xFF;
  }
}
