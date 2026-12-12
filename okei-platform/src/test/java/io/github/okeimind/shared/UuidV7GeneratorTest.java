package io.github.okeimind.shared;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.random.RandomGenerator;
import org.junit.jupiter.api.Test;

class UuidV7GeneratorTest {

  private static final int ONE_MILLION = 1_000_000;
  private static final Instant START = Instant.parse("2026-12-11T13:15:30.123Z");

  @Test
  void idCarriesVersionVariantAndTheClockMillisecond() {
    UuidV7Generator generator = new UuidV7Generator(Clock.fixed(START, ZoneOffset.UTC));

    UUID id = generator.next();

    assertThat(id.version()).isEqualTo(7);
    assertThat(id.variant()).isEqualTo(2);
    assertThat(id.getMostSignificantBits() >>> 16).isEqualTo(START.toEpochMilli());
    assertThat(id.toString()).startsWith(String.format("%08x", START.toEpochMilli() >>> 16));
  }

  @Test
  void millionIdsWithAFixedClockAreUniqueAndStrictlyOrdered() {
    UuidV7Generator generator = new UuidV7Generator(Clock.fixed(START, ZoneOffset.UTC));

    assertUniqueAndStrictlyOrdered(generate(generator, ONE_MILLION));
  }

  @Test
  void millionIdsWithAnAdvancingSimulatedClockAreUniqueAndStrictlyOrdered() {
    MutableClock clock = new MutableClock(START, ZoneOffset.UTC);
    UuidV7Generator generator = new UuidV7Generator(clock);
    List<UUID> ids = new ArrayList<>(ONE_MILLION);
    for (int i = 0; i < ONE_MILLION; i++) {
      if (i % 1_000 == 0) {
        clock.advance(Duration.ofMillis(1));
      }
      ids.add(generator.next());
    }

    assertUniqueAndStrictlyOrdered(ids);
    assertThat(ids.getLast().getMostSignificantBits() >>> 16)
        .isEqualTo(START.toEpochMilli() + ONE_MILLION / 1_000);
  }

  @Test
  void millionIdsWithTheRealClockAreUniqueAndStrictlyOrdered() {
    UuidV7Generator generator = new UuidV7Generator(Clock.systemUTC());

    assertUniqueAndStrictlyOrdered(generate(generator, ONE_MILLION));
  }

  @Test
  void millionIdsFromSeveralThreadsAreUniqueAndOrderedWithinEachThread() throws Exception {
    UuidV7Generator generator = new UuidV7Generator(Clock.systemUTC());
    int threads = 4;
    List<Callable<List<UUID>>> tasks = new ArrayList<>();
    for (int t = 0; t < threads; t++) {
      tasks.add(() -> generate(generator, ONE_MILLION / threads));
    }

    Set<UUID> all = new HashSet<>(ONE_MILLION);
    try (ExecutorService executor = Executors.newFixedThreadPool(threads)) {
      for (Future<List<UUID>> result : executor.invokeAll(tasks)) {
        List<UUID> ids = result.get();
        assertStrictlyOrdered(ids);
        all.addAll(ids);
      }
    }

    assertThat(all).hasSize(ONE_MILLION);
  }

  @Test
  void clockGoingBackwardsKeepsTheOrder() {
    MutableClock clock = new MutableClock(START, ZoneOffset.UTC);
    UuidV7Generator generator = new UuidV7Generator(clock);
    UUID before = generator.next();

    clock.set(START.minusSeconds(5));
    UUID after = generator.next();

    assertThat(after.toString()).isGreaterThan(before.toString());
    assertThat(after.getMostSignificantBits() >>> 16).isEqualTo(START.toEpochMilli());
  }

  @Test
  void exhaustedCounterMovesToTheNextMillisecond() {
    UuidV7Generator generator =
        new UuidV7Generator(Clock.fixed(START, ZoneOffset.UTC), new MaxRandom());
    long maxCounter = (1L << 42) - 1;
    generator.startAt(START.toEpochMilli(), maxCounter - 1);

    UUID last = generator.next();
    UUID rolled = generator.next();

    assertThat(last.getMostSignificantBits() >>> 16).isEqualTo(START.toEpochMilli());
    assertThat(rolled.getMostSignificantBits() >>> 16).isEqualTo(START.toEpochMilli() + 1);
    assertThat(rolled.toString()).isGreaterThan(last.toString());
  }

  @Test
  void counterStartsWithTheTopBitClearedToLeaveRoomForIncrements() {
    UuidV7Generator generator =
        new UuidV7Generator(Clock.fixed(START, ZoneOffset.UTC), new MaxRandom());

    UUID id = generator.next();

    long counterHigh = id.getMostSignificantBits() & 0xFFF;
    assertThat(counterHigh).isEqualTo(0x7FF);
  }

  @Test
  void clockBeforeTheEpochIsRejected() {
    UuidV7Generator generator =
        new UuidV7Generator(Clock.fixed(Instant.parse("1969-12-31T23:59:59Z"), ZoneOffset.UTC));

    assertThatThrownBy(generator::next).isInstanceOf(IllegalStateException.class);
  }

  private static List<UUID> generate(UuidV7Generator generator, int count) {
    List<UUID> ids = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      ids.add(generator.next());
    }
    return ids;
  }

  private static void assertUniqueAndStrictlyOrdered(List<UUID> ids) {
    assertThat(new HashSet<>(ids)).hasSize(ids.size());
    assertStrictlyOrdered(ids);
  }

  /** Confere a ordem pelo texto, que é a ordem do banco, e por {@link UUID#compareTo}. */
  private static void assertStrictlyOrdered(List<UUID> ids) {
    for (int i = 1; i < ids.size(); i++) {
      UUID previous = ids.get(i - 1);
      UUID current = ids.get(i);
      if (previous.toString().compareTo(current.toString()) >= 0
          || previous.compareTo(current) >= 0) {
        throw new AssertionError("Out of order at " + i + ": " + previous + " then " + current);
      }
    }
  }

  /** Fonte "aleatória" que devolve sempre todos os bits ligados. */
  private static final class MaxRandom implements RandomGenerator {
    @Override
    public long nextLong() {
      return -1L;
    }
  }
}
