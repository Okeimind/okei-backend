package archfixtures.clock.envelopes;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Date;

public class ClockInjectedService {
  private final Clock clock;

  public ClockInjectedService(Clock clock) {
    this.clock = clock;
  }

  Instant instant() {
    return Instant.now(clock);
  }

  OffsetDateTime offset() {
    return OffsetDateTime.now(clock);
  }

  Date date() {
    return new Date(clock.millis());
  }

  Clock truncated() {
    return Clock.tick(clock, Duration.ofSeconds(1));
  }

  long elapsedNanos(long start) {
    return System.nanoTime() - start;
  }
}
