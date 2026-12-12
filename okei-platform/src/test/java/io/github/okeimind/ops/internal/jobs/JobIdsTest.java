package io.github.okeimind.ops.internal.jobs;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.SplittableRandom;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class JobIdsTest {

  private static final Instant NOW = Instant.parse("2026-03-02T12:00:00.123Z");

  @Test
  void generatesVersionSevenIdsWithTheClockMillisecondsUpFront() {
    JobIds ids = new JobIds(Clock.fixed(NOW, ZoneOffset.UTC), new SplittableRandom(7));

    UUID id = ids.next();

    assertThat(id.version()).isEqualTo(7);
    assertThat(id.variant()).isEqualTo(2);
    assertThat(id.getMostSignificantBits() >>> 16).isEqualTo(NOW.toEpochMilli());
    assertThat(ids.next()).isNotEqualTo(id);
  }

  @Test
  void laterClockGivesALargerId() {
    UUID earlier = new JobIds(Clock.fixed(NOW, ZoneOffset.UTC)).next();
    UUID later = new JobIds(Clock.fixed(NOW.plusMillis(1), ZoneOffset.UTC)).next();

    assertThat(later.toString()).isGreaterThan(earlier.toString());
  }
}
