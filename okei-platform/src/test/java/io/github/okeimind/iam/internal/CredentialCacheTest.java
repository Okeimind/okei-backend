package io.github.okeimind.iam.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.iam.SecretHash;
import io.github.okeimind.shared.MutableClock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/** Cache da {@code resolve_credential}: 15 segundos pelo relógio injetado, teto e sem negativo. */
class CredentialCacheTest {

  private final MutableClock clock =
      new MutableClock(Instant.parse("2026-05-04T10:00:00Z"), ZoneOffset.UTC);
  private final AtomicInteger loads = new AtomicInteger();

  private Optional<ResolvedCredential> load(String keyId) {
    loads.incrementAndGet();
    return Optional.of(credential());
  }

  @Test
  void entryIsReusedForFifteenSecondsAndThenReloaded() {
    CredentialCache cache = new CredentialCache(clock, 10);

    cache.get("a", this::load);
    clock.advance(Duration.ofMillis(14_999));
    cache.get("a", this::load);
    assertThat(loads).hasValue(1);

    clock.advance(Duration.ofMillis(1));
    cache.get("a", this::load);
    assertThat(loads).hasValue(2);
  }

  @Test
  void entryLoadedInTheFutureIsReloadedWhenTheClockGoesBack() {
    CredentialCache cache = new CredentialCache(clock, 10);
    cache.get("a", this::load);

    clock.advance(Duration.ofSeconds(-1));
    cache.get("a", this::load);

    assertThat(loads).hasValue(2);
  }

  @Test
  void unknownKeyIdsAreNotStored() {
    CredentialCache cache = new CredentialCache(clock, 1_000);

    for (int i = 0; i < 100_000; i++) {
      cache.get(Integer.toHexString(i), keyId -> Optional.empty());
    }

    assertThat(cache.size()).isZero();
  }

  @Test
  void sizeNeverPassesTheCeiling() {
    CredentialCache cache = new CredentialCache(clock, 1_000);

    for (int i = 0; i < 100_000; i++) {
      cache.get(Integer.toHexString(i), this::load);
      assertThat(cache.size()).isLessThanOrEqualTo(1_000);
    }
    assertThat(cache.size()).isEqualTo(1_000);
  }

  @Test
  void leastRecentlyUsedEntryLeavesFirst() {
    CredentialCache cache = new CredentialCache(clock, 2);
    cache.get("a", this::load);
    cache.get("b", this::load);
    cache.get("a", this::load);
    cache.get("c", this::load);
    loads.set(0);

    cache.get("a", this::load);
    cache.get("b", this::load);

    assertThat(loads).hasValue(1);
  }

  @Test
  void ceilingBelowOneIsRefused() {
    assertThatThrownBy(() -> new CredentialCache(clock, 0))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void cachedCredentialTextLeavesTheRowOut() {
    ResolvedCredential credential = credential();

    assertThat(credential).hasToString("ResolvedCredential[redacted]");
    assertThat("" + credential)
        .doesNotContain(credential.id().toString())
        .doesNotContain(HexFormat.of().formatHex(credential.secretHash().bytes()).substring(0, 8));
  }

  static ResolvedCredential credential() {
    byte[] hash = new byte[SecretHash.LENGTH];
    new java.security.SecureRandom().nextBytes(hash);
    return new ResolvedCredential(
        UUID.randomUUID(),
        UUID.randomUUID(),
        UUID.randomUUID(),
        "production",
        SecretHash.of(hash),
        List.of("envelopes:read"),
        null,
        "active",
        "active");
  }
}
