package io.github.okeimind.privacy.internal.keys;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.privacy.DestructionReason;
import io.github.okeimind.privacy.KeyEnvironment;
import io.github.okeimind.privacy.Tombstone;
import io.github.okeimind.shared.MutableClock;
import io.github.okeimind.shared.adapters.worm.SimulatedWorm;
import io.github.okeimind.shared.adapters.worm.SimulatedWorm.Provider;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** A lápide gravada duas vezes, uma depois da outra, em cada jeito de o provedor gravar. */
class WormTombstonesTest {

  private static final Instant FIRST = Instant.parse("2026-12-24T03:30:00.250Z");

  @ParameterizedTest
  @EnumSource(Provider.class)
  void aRepeatedTombstoneReturnsTheOriginalAndLeavesOneVersion(Provider kind) {
    try (SimulatedWorm provider = SimulatedWorm.start(new MutableClock(FIRST, ZoneOffset.UTC))) {
      WormTombstones tombstones = new WormTombstones(provider.port(kind));
      UUID keyRef = UUID.randomUUID();
      Tombstone original = new Tombstone(keyRef, FIRST, DestructionReason.RETENTION);
      Tombstone repeated =
          new Tombstone(keyRef, FIRST.plus(1, ChronoUnit.HOURS), DestructionReason.DATA_SUBJECT);

      assertThat(tombstones.putIfAbsent(KeyEnvironment.PRODUCTION, original)).isEmpty();
      assertThat(tombstones.putIfAbsent(KeyEnvironment.PRODUCTION, repeated)).hasValue(original);

      assertThat(
              provider.server.stored(
                  provider.production, TombstoneWormKeys.of(KeyEnvironment.PRODUCTION, keyRef)))
          .hasSize(1);
      assertThat(provider.server.count("PutObject")).isEqualTo(1);
    }
  }
}
