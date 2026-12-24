package io.github.okeimind.audit.anchor;

import io.github.okeimind.audit.AuditScope;
import io.github.okeimind.audit.verify.AnchorLeaf;
import io.github.okeimind.shared.MutableClock;
import io.github.okeimind.shared.adapters.worm.VersionAppendingWorm;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.UUID;

/**
 * Montagem dos testes de unidade da âncora, sem Docker: banco em memória, a WORM em memória que
 * também acrescenta versões, a TSA do {@code okei-devtools} em memória e o relógio simulado.
 */
final class UnitRig {

  final MutableClock clock;
  final InMemoryAnchorStore store = new InMemoryAnchorStore();
  final VersionAppendingWorm worm = new VersionAppendingWorm();
  final FakeTimestamps timestamps;
  final SimpleMeterRegistry registry = new SimpleMeterRegistry();
  final AnchorMetrics metrics;

  UnitRig(Instant start) {
    clock = new MutableClock(start, ZoneOffset.UTC);
    timestamps = new FakeTimestamps(clock);
    metrics = new AnchorMetrics(registry, clock);
  }

  Checkpointer checkpointer() {
    return checkpointer(Checkpointer.Hooks.NONE);
  }

  Checkpointer checkpointer(Checkpointer.Hooks hooks) {
    return new Checkpointer(store, worm, timestamps, clock, metrics, hooks);
  }

  /** Cabeça de um escopo de envelope novo, com hash derivado do nome. */
  static AnchorLeaf head(String name, long seq) {
    UUID id = UUID.nameUUIDFromBytes(name.getBytes(StandardCharsets.UTF_8));
    return new AnchorLeaf(AuditScope.envelope(id), seq, hash(name + "#" + seq));
  }

  static String hash(String text) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }
}
