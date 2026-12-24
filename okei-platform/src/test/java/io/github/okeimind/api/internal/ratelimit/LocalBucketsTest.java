package io.github.okeimind.api.internal.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.api.internal.ratelimit.BucketStateRepository.ClockTimeMeter;
import io.github.okeimind.shared.MutableClock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;

/**
 * Baldes locais da instância. A chave sai da memória quando o balde volta a encher, e só o teto
 * ocupado por baldes ainda gastos deixa a chave nova sem lugar. O saldo visto no balde global não
 * devolve ficha gasta só no local, que o banco não conhece. O relógio é o simulado.
 */
class LocalBucketsTest {

  private static final int BURST = 100;
  private static final long PER_MINUTE = 600;

  private final MutableClock clock =
      new MutableClock(Instant.parse("2026-12-23T10:00:00Z"), ZoneOffset.UTC);
  private final ClockTimeMeter time = new ClockTimeMeter(clock);

  @Test
  void refilledKeysLeaveTheMapAndMakeRoomForANewKey() {
    LocalBuckets local = new LocalBuckets(3, time);
    for (int i = 0; i < 3; i++) {
      drain(local, key(i));
    }
    assertThat(decide(local, key(9))).isInstanceOf(LocalBuckets.Decision.Full.class);

    clock.advance(Duration.ofSeconds(10));

    assertThat(decide(local, key(9))).isEqualTo(new LocalBuckets.Decision.Approved(BURST - 1, 0));
    assertThat(local.size()).isEqualTo(1);
  }

  /** O tráfego saudável também ocupa lugar, porque o saldo visto fica guardado. */
  @Test
  void keysSeenInTheGlobalBucketLeaveTheMapWhenRefilled() {
    LocalBuckets local = new LocalBuckets(3, time);
    for (int i = 0; i < 3; i++) {
      seen(local, key(i), 0);
    }

    clock.advance(Duration.ofHours(1));
    seen(local, key(9), BURST - 1);

    assertThat(local.size()).isEqualTo(1);
    assertThat(drain(local, key(9))).isEqualTo(BURST - 1);
  }

  /** A chave sai no instante em que enche, mesmo com outra procura por lugar logo antes. */
  @Test
  void aKeyMakesRoomAsSoonAsItRefills() {
    LocalBuckets local = new LocalBuckets(1, time);
    decide(local, key(1));
    assertThat(decide(local, key(2))).isInstanceOf(LocalBuckets.Decision.Full.class);

    clock.advance(Duration.ofMillis(99));
    assertThat(decide(local, key(2))).isInstanceOf(LocalBuckets.Decision.Full.class);
    clock.advance(Duration.ofMillis(1));

    assertThat(decide(local, key(2))).isInstanceOf(LocalBuckets.Decision.Approved.class);
  }

  /** A chave gasta de novo depois de entrar não sai pelo vencimento antigo. */
  @Test
  void aSpentKeyKeepsItsBalanceWhileOthersAreRemoved() {
    LocalBuckets local = new LocalBuckets(2, time);
    decide(local, key(1));
    decide(local, key(2));
    clock.advance(Duration.ofMillis(100));
    drain(local, key(1));

    assertThat(decide(local, key(3))).isInstanceOf(LocalBuckets.Decision.Approved.class);

    assertThat(local.size()).isEqualTo(2);
    assertThat(decide(local, key(1))).isInstanceOf(LocalBuckets.Decision.Rejected.class);
  }

  @Test
  void aBalanceSeenDoesNotGiveBackTokensSpentOnlyLocally() {
    LocalBuckets local = new LocalBuckets(10, time);
    byte[] key = key(1);
    seen(local, key, 99);
    assertThat(drain(local, key)).isEqualTo(99);

    for (int available = 98; available > 90; available--) {
      seen(local, key, available);
      assertThat(drain(local, key)).as("global at %d", available).isZero();
    }
  }

  /** Fichas gastas nos dois baldes se somam: 50 no local e 50 no global esgotam a capacidade. */
  @Test
  void tokensSpentLocallyAreSubtractedFromTheBalanceSeen() {
    LocalBuckets local = new LocalBuckets(10, time);
    byte[] key = key(1);
    seen(local, key, 100);
    for (int i = 0; i < 50; i++) {
      decide(local, key);
    }

    seen(local, key, 60);
    seen(local, key, 60);

    assertThat(drain(local, key)).isEqualTo(10);
  }

  /** O saldo de um comando anterior, gravado depois do seguinte, não sobe o saldo local. */
  @Test
  void anOlderBalanceRecordedLateIsIgnored() {
    LocalBuckets local = new LocalBuckets(10, time);
    byte[] key = key(1);
    seen(local, key, 5);
    seen(local, key, 80);

    assertThat(drain(local, key)).isEqualTo(5);
  }

  /** O tempo repõe as fichas gastas no local: um balde global cheio desde então vale inteiro. */
  @Test
  void refillPaysBackTheLocalSpending() {
    LocalBuckets local = new LocalBuckets(10, time);
    byte[] key = key(1);
    seen(local, key, 100);
    drain(local, key);

    clock.advance(Duration.ofSeconds(4));
    seen(local, key, 100);
    assertThat(drain(local, key)).isEqualTo(40);

    clock.advance(Duration.ofSeconds(10));
    seen(local, key, 100);
    assertThat(drain(local, key)).isEqualTo(BURST);
  }

  /** Um minuto de {@code ok} e falha alternados não passa da rajada mais a reposição. */
  @Test
  void alternatingBetweenBothBucketsStaysWithinThePolicy() {
    LocalBuckets local = new LocalBuckets(10, time);
    byte[] key = key(1);
    int approved = 0;
    // O balde global: uma ficha gasta por segundo, sempre reposta antes da próxima.
    for (int second = 0; second < 60; second++) {
      seen(local, key, BURST - 1);
      approved += 1 + drain(local, key);
      clock.advance(Duration.ofSeconds(1));
    }

    assertThat(approved).isLessThanOrEqualTo(BURST + 600);
  }

  private void seen(LocalBuckets local, byte[] key, long available) {
    local.recordSeen(key, BURST, PER_MINUTE, available, time.currentTimeNanos());
  }

  private static LocalBuckets.Decision decide(LocalBuckets local, byte[] key) {
    return local.decide(key, BURST, PER_MINUTE);
  }

  /** Gasta o balde até a recusa e diz quantas passaram. */
  private static int drain(LocalBuckets local, byte[] key) {
    int approved = 0;
    while (decide(local, key) instanceof LocalBuckets.Decision.Approved) {
      approved++;
    }
    return approved;
  }

  private static byte[] key(int value) {
    byte[] key = new byte[32];
    key[0] = (byte) value;
    return key;
  }
}
