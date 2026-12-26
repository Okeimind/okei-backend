package io.github.okeimind.api.internal.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.api.internal.ratelimit.BucketStateRepository.ClockTimeMeter;
import io.github.okeimind.api.internal.ratelimit.LocalBuckets.Decision.Approved;
import io.github.okeimind.shared.MutableClock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * Baldes locais da instância. A chave sai da memória quando o balde volta a encher, e só o teto
 * ocupado por baldes ainda gastos deixa a chave nova sem lugar. O saldo visto no balde global não
 * devolve ficha gasta só no local, que o banco não conhece. Os casos que valem para toda classe de
 * balde rodam com as políticas da credencial, das rotas públicas e das tentativas inválidas. O
 * relógio é o simulado.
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

  /** A ficha reservada não aprova mais ninguém, e a devolvida volta inteira. */
  @Test
  void aReservedTokenIsNobodyElsesUntilItIsReleased() {
    LocalBuckets local = new LocalBuckets(3, time);
    LocalBuckets.Held first = held(local, 2, 60);
    LocalBuckets.Held second = held(local, 2, 60);

    assertThat(local.reserve(key(1), 2, 60))
        .isEqualTo(new LocalBuckets.Refused(Duration.ofSeconds(1).toNanos()));
    first.release();
    first.release();
    LocalBuckets.Held third = held(local, 2, 60);
    assertThat(local.reserve(key(1), 2, 60)).isInstanceOf(LocalBuckets.Refused.class);

    assertThat(second.spend()).isEqualTo(new Approved(0, Duration.ofSeconds(1).toNanos()));
    assertThat(second.spend()).isEqualTo(new Approved(0, Duration.ofSeconds(1).toNanos()));
    second.release();
    third.release();
    held(local, 2, 60).spend();
    assertThat(local.reserve(key(1), 2, 60)).isInstanceOf(LocalBuckets.Refused.class);
  }

  /** Devolver uma ficha depois de o balde encher não cria uma ficha a mais. */
  @Test
  void aTokenReleasedAfterTheRefillAddsNothing() {
    LocalBuckets local = new LocalBuckets(3, time);
    LocalBuckets.Held slow = held(local, 2, 60);
    clock.advance(Duration.ofMinutes(1));
    held(local, 2, 60).spend();

    slow.release();

    held(local, 2, 60).spend();
    assertThat(local.reserve(key(1), 2, 60)).isInstanceOf(LocalBuckets.Refused.class);
  }

  /** O balde cheio com uma ficha reservada fica no mapa: gasta depois, ela ainda conta. */
  @Test
  void aBucketWithAReservedTokenStaysInTheMap() {
    LocalBuckets local = new LocalBuckets(3, time);
    LocalBuckets.Held slow = held(local, 1, 60);
    clock.advance(Duration.ofMinutes(1));
    decide(local, key(2));
    assertThat(local.size()).isEqualTo(2);

    slow.spend();
    assertThat(local.reserve(key(1), 1, 60)).isInstanceOf(LocalBuckets.Refused.class);

    clock.advance(Duration.ofMinutes(1));
    decide(local, key(3));
    assertThat(local.size()).isEqualTo(1);
  }

  @Test
  void aBucketFullOfReservationsRefusesAndHasNoPlaceForAnotherKey() {
    LocalBuckets local = new LocalBuckets(1, time);
    held(local, 1, 60);

    assertThat(local.reserve(key(1), 1, 60)).isInstanceOf(LocalBuckets.Refused.class);
    assertThat(local.reserve(key(2), 1, 60)).isEqualTo(new LocalBuckets.NoPlace());
  }

  /** A espera conhecida não gasta nem cria balde. */
  @Test
  void theKnownWaitOnlyLooks() {
    LocalBuckets local = new LocalBuckets(3, time);
    assertThat(local.knownWait(key(1))).isZero();
    assertThat(local.size()).isZero();

    seen(local, key(1), 1);
    assertThat(local.knownWait(key(1))).isZero();
    assertThat(local.knownWait(key(1))).isZero();
    assertThat(decide(local, key(1))).isInstanceOf(Approved.class);
    assertThat(local.knownWait(key(1))).isEqualTo(Duration.ofMillis(100).toNanos());
  }

  private static LocalBuckets.Held held(LocalBuckets local, long capacity, long perMinute) {
    LocalBuckets.Attempt attempt = local.reserve(key(1), capacity, perMinute);
    assertThat(attempt).isInstanceOf(LocalBuckets.Held.class);
    return (LocalBuckets.Held) attempt;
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

  /**
   * Uma requisição pega o balde da chave e, antes de gastar, outra o tira do mapa porque ele
   * encheu. A primeira gasta do balde que ficou no mapa, e a chave não tem a capacidade em dobro.
   */
  @ParameterizedTest
  @CsvSource({"100, 600", "30, 30", "5, 5", "1, 60"})
  void aRequestHoldingARemovedBucketSpendsFromTheNewOne(long capacity, long perMinute)
      throws Exception {
    LocalBuckets local = new LocalBuckets(5, time);
    assertThat(local.decide(key(1), capacity, perMinute)).isInstanceOf(Approved.class);
    clock.advance(windowOf(capacity, perMinute));
    AtomicReference<LocalBuckets.Decision> held = new AtomicReference<>();
    Thread holder = new Thread(() -> held.set(local.decide(key(1), capacity, perMinute)));

    synchronized (onlyEntryOf(local)) {
      holder.start();
      awaitBlocked(holder);
      // A chave 1 está cheia e sai do mapa enquanto a requisição espera a trava do balde dela.
      assertThat(local.decide(key(2), capacity, perMinute)).isInstanceOf(Approved.class);
      assertThat(local.size()).isEqualTo(1);
    }
    holder.join(TimeUnit.SECONDS.toMillis(30));

    assertThat(held.get()).isInstanceOf(Approved.class);
    assertThat(drain(local, key(1), capacity, perMinute)).isEqualTo(capacity - 1);
  }

  /**
   * O local dá a capacidade inteira e o banco, sem saber, aprova mais uma capacidade. O saldo local
   * fica negativo: a reposição da primeira janela paga a dívida, e só a da segunda enche o balde.
   */
  @ParameterizedTest
  @CsvSource({"100, 600", "30, 30", "5, 5", "1, 60"})
  void tokensApprovedByBothBucketsLeaveADebtThatTimePaysBack(long capacity, long perMinute) {
    LocalBuckets local = new LocalBuckets(10, time);
    byte[] key = key(1);
    local.recordSeen(key, capacity, perMinute, capacity, time.currentTimeNanos());
    assertThat(drain(local, key, capacity, perMinute)).isEqualTo(capacity);
    local.recordSeen(key, capacity, perMinute, 0, time.currentTimeNanos());

    clock.advance(windowOf(capacity, perMinute));
    assertThat(drain(local, key, capacity, perMinute)).as("after one window").isZero();

    clock.advance(windowOf(capacity, perMinute));
    assertThat(drain(local, key, capacity, perMinute)).as("after two").isEqualTo(capacity);
  }

  /**
   * Sequências ao acaso, com semente fixa, de gasto no global, de gasto no local e de saldo gravado
   * com atraso: o aprovado nunca passa de uma capacidade em cada balde mais uma reposição só.
   */
  @ParameterizedTest
  @CsvSource({"100, 600", "30, 30", "5, 5"})
  void randomSequencesNeverApproveMoreThanBothBuckets(int capacity, long perMinute) {
    long perToken = Duration.ofMinutes(1).toNanos() / perMinute;
    for (int seed = 0; seed < 300; seed++) {
      Random random = new Random(seed);
      LocalBuckets local = new LocalBuckets(10, time);
      byte[] key = key(7);
      long start = time.currentTimeNanos();
      long globalZeroAt = start - capacity * perToken;
      long approved = 0;
      long late = -1;
      long lateAt = 0;
      for (int step = 0; step < 100; step++) {
        clock.advance(Duration.ofNanos(random.nextLong(4 * perToken)));
        long now = time.currentTimeNanos();
        globalZeroAt = Math.max(globalZeroAt, now - capacity * perToken);
        int wanted = 1 + random.nextInt(capacity);
        switch (random.nextInt(3)) {
          case 0 -> {
            long taken = Math.min(wanted, (now - globalZeroAt) / perToken);
            globalZeroAt += taken * perToken;
            approved += taken;
            local.recordSeen(key, capacity, perMinute, (now - globalZeroAt) / perToken, now);
          }
          case 1 -> {
            for (int i = 0; i < wanted; i++) {
              if (local.decide(key, capacity, perMinute) instanceof Approved) {
                approved++;
              }
            }
          }
          default -> {
            if (late >= 0) {
              local.recordSeen(key, capacity, perMinute, late, lateAt);
            }
            late = (now - globalZeroAt) / perToken;
            lateAt = now;
          }
        }
        assertThat(approved)
            .as("seed %d step %d", seed, step)
            .isLessThanOrEqualTo(2L * capacity + (now - start) / perToken + 1);
      }
    }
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
    return drain(local, key, BURST, PER_MINUTE);
  }

  private static int drain(LocalBuckets local, byte[] key, long capacity, long perMinute) {
    int approved = 0;
    while (local.decide(key, capacity, perMinute) instanceof Approved) {
      approved++;
    }
    return approved;
  }

  /** O tempo para o balde vazio encher. */
  private static Duration windowOf(long capacity, long perMinute) {
    return Duration.ofMinutes(1).dividedBy(perMinute).multipliedBy(capacity);
  }

  /** O objeto do único balde do mapa, que é também a trava dele. */
  private static Object onlyEntryOf(LocalBuckets local) {
    Map<?, ?> entries = (Map<?, ?>) ReflectionTestUtils.getField(local, "entries");
    return entries.values().iterator().next();
  }

  private static void awaitBlocked(Thread thread) {
    long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
    while (thread.getState() != Thread.State.BLOCKED && System.nanoTime() < until) {
      Thread.onSpinWait();
    }
    assertThat(thread.getState()).isEqualTo(Thread.State.BLOCKED);
  }

  private static byte[] key(int value) {
    byte[] key = new byte[32];
    key[0] = (byte) value;
    return key;
  }
}
