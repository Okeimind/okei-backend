package io.github.okeimind.privacy.internal.keys;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.shared.MutableClock;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.SplittableRandom;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/**
 * Leitura do cache correndo junto com substituição, retirada, varredura e vencimento da mesma
 * entrada. Cada valor guardado tem a chave, a geração e um padrão derivado das duas; uma leitura
 * presente que não confere com o padrão (zerada ou meio zerada) é uma leitura danificada.
 */
class KeyCacheConcurrencyTest {

  private static final int KEYS = 8;
  private static final Duration RUN = Duration.ofSeconds(3);

  /** 32 bytes: chave (4), geração (4) e 24 bytes que dependem das duas e nunca são todos zero. */
  static byte[] valueOf(int key, int generation) {
    ByteBuffer buffer = ByteBuffer.allocate(32).putInt(key).putInt(generation);
    for (int i = 8; i < 32; i++) {
      buffer.put((byte) (key * 31 + generation * 17 + i * 7 + 1 | 1));
    }
    return buffer.array();
  }

  static boolean intact(int key, byte[] value) {
    if (value.length != 32) {
      return false;
    }
    ByteBuffer buffer = ByteBuffer.wrap(value);
    return buffer.getInt() == key && java.util.Arrays.equals(value, valueOf(key, buffer.getInt()));
  }

  @Test
  void readsRacingWithReplaceRemoveSweepAndExpiryAlwaysReturnTheStoredValue() throws Exception {
    MutableClock clock =
        new MutableClock(Instant.parse("2026-12-12T10:00:00.500Z"), ZoneOffset.UTC);
    KeyCache<Integer> cache = new KeyCache<>(clock);
    AtomicBoolean running = new AtomicBoolean(true);
    AtomicLong reads = new AtomicLong();
    AtomicLong present = new AtomicLong();
    AtomicLong damaged = new AtomicLong();
    AtomicLong writes = new AtomicLong();
    List<Thread> threads = new ArrayList<>();
    CountDownLatch start = new CountDownLatch(1);

    for (int r = 0; r < 6; r++) {
      int seed = r;
      threads.add(
          Thread.ofPlatform()
              .unstarted(() -> {
                SplittableRandom random = new SplittableRandom(seed);
                await(start);
                while (running.get()) {
                  int key = random.nextInt(KEYS);
                  Optional<byte[]> value = cache.get(key);
                  reads.incrementAndGet();
                  if (value.isPresent()) {
                    present.incrementAndGet();
                    if (!intact(key, value.get())) {
                      damaged.incrementAndGet();
                    }
                  }
                }
              }));
    }
    for (int w = 0; w < 2; w++) {
      int seed = 100 + w;
      threads.add(
          Thread.ofPlatform()
              .unstarted(() -> {
                SplittableRandom random = new SplittableRandom(seed);
                await(start);
                int generation = seed * 1_000_000;
                while (running.get()) {
                  int key = random.nextInt(KEYS);
                  cache.put(key, valueOf(key, generation++));
                  writes.incrementAndGet();
                  if (random.nextInt(4) == 0) {
                    cache.remove(random.nextInt(KEYS));
                  }
                }
              }));
    }
    threads.add(
        Thread.ofPlatform()
            .unstarted(() -> {
              await(start);
              while (running.get()) {
                cache.sweep();
              }
            }));
    threads.add(
        Thread.ofPlatform()
            .unstarted(() -> {
              await(start);
              while (running.get()) {
                clock.advance(Duration.ofSeconds(61));
                Thread.onSpinWait();
              }
            }));

    threads.forEach(Thread::start);
    start.countDown();
    Thread.sleep(RUN.toMillis());
    running.set(false);
    for (Thread thread : threads) {
      thread.join();
    }

    String report =
        "KeyCache: %d leituras, %d presentes, %d danificadas, %d gravações em %d s%n"
            .formatted(reads.get(), present.get(), damaged.get(), writes.get(), RUN.toSeconds());
    Path out = Path.of("target", "key-cache-concurrency.txt");
    Files.createDirectories(out.getParent());
    Files.writeString(out, report);
    assertThat(present.get()).as(report).isGreaterThan(100_000);
    assertThat(damaged.get()).as(report).isZero();
  }

  private static void await(CountDownLatch latch) {
    try {
      latch.await();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }
}
