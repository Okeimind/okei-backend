package io.github.okeimind.audit.verify;

import java.time.Clock;
import java.time.Instant;
import java.util.Objects;

/** Limite de tempo da verificação, medido pelo relógio injetado. */
final class Deadline {

  private final Clock clock;
  private final Instant end;

  Deadline(Clock clock, VerifierOptions options) {
    this.clock = Objects.requireNonNull(clock, "clock");
    this.end = clock.instant().plus(options.timeLimit());
  }

  boolean expired() {
    return clock.instant().isAfter(end);
  }
}
