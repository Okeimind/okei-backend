package io.github.okeimind.api.internal.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.shared.MutableClock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * Teto de linhas de uma classe, sobre uma tabela em memória: a chave nova passa até o teto e nunca
 * além dele, também com chamadas simultâneas; a que já tem linha passa sempre; a tabela é contada
 * no máximo uma vez por segundo; no teto, as linhas vencidas saem; e a contagem que falha vale como
 * teto cheio. Com o teto de linhas novas por minuto, o excesso entre instâncias tem limite.
 */
class BucketCeilingTest {

  private final MutableClock clock =
      new MutableClock(Instant.parse("2026-12-23T10:00:00Z"), ZoneOffset.UTC);
  private final MemoryTable table = new MemoryTable();

  @Test
  void newKeysStopAtTheCeilingAndKnownKeysKeepPassing() {
    BucketCeiling ceiling = new BucketCeiling(table, 3, clock);

    assertThat(createUpTo(ceiling, 0, 10)).isEqualTo(3);
    assertThat(ceiling.admits(key(0))).isTrue();
    assertThat(ceiling.admits(key(2))).isTrue();
    assertThat(ceiling.admits(key(9))).isFalse();
    assertThat(table.rows).hasSize(3);
  }

  /** Mil chaves novas no mesmo segundo custam uma contagem, e as já criadas entram na conta. */
  @Test
  void tableIsCountedAtMostOncePerSecond() {
    BucketCeiling ceiling = new BucketCeiling(table, 500, clock);

    assertThat(createUpTo(ceiling, 0, 1_000)).isEqualTo(500);
    assertThat(table.counts.get()).isEqualTo(1);

    clock.advance(BucketCeiling.RECOUNT);
    assertThat(ceiling.admits(key(1_001))).isFalse();
    assertThat(ceiling.admits(key(1_002))).isFalse();
    assertThat(table.counts.get()).isEqualTo(2);
  }

  /** O que outra instância criou aparece na contagem seguinte. */
  @Test
  void rowsOfAnotherInstanceCountAfterTheRecount() {
    BucketCeiling ceiling = new BucketCeiling(table, 10, clock);
    assertThat(createUpTo(ceiling, 0, 2)).isEqualTo(2);
    for (int i = 100; i < 108; i++) {
      table.create(key(i), clock.instant().plusSeconds(60));
    }

    clock.advance(BucketCeiling.RECOUNT);

    assertThat(createUpTo(ceiling, 2, 5)).isZero();
    assertThat(table.rows).hasSize(10);
  }

  @Test
  void expiredRowsLeaveAtTheCeilingAndMakeRoom() {
    BucketCeiling ceiling = new BucketCeiling(table, 4, clock);
    assertThat(createUpTo(ceiling, 0, 6)).isEqualTo(4);

    clock.advance(Duration.ofSeconds(59));
    assertThat(ceiling.admits(key(50))).isFalse();
    assertThat(table.rows).hasSize(4);

    clock.advance(Duration.ofSeconds(2));
    assertThat(createUpTo(ceiling, 50, 60)).isEqualTo(4);
    assertThat(table.rows).hasSize(4);
  }

  @Test
  void failedCountRefusesNewKeysUntilTheNextCount() {
    BucketCeiling ceiling = new BucketCeiling(table, 10, clock);
    table.create(key(1), clock.instant().plusSeconds(60));
    table.failCount = true;

    assertThatThrownBy(() -> ceiling.admits(key(2))).isInstanceOf(IllegalStateException.class);
    table.failCount = false;
    assertThat(ceiling.admits(key(2))).isFalse();
    assertThat(ceiling.admits(key(1))).isTrue();

    clock.advance(BucketCeiling.RECOUNT);
    assertThat(ceiling.admits(key(2))).isTrue();
  }

  @Test
  void simultaneousNewKeysNeverPassTheCeiling() throws Exception {
    BucketCeiling ceiling = new BucketCeiling(table, 50, clock);
    ExecutorService callers = Executors.newFixedThreadPool(8);
    try {
      List<Future<Integer>> created = new ArrayList<>();
      for (int thread = 0; thread < 8; thread++) {
        int from = thread * 1_000;
        created.add(callers.submit(() -> createUpTo(ceiling, from, from + 200)));
      }
      int total = 0;
      for (Future<Integer> each : created) {
        total += each.get(30, TimeUnit.SECONDS);
      }
      assertThat(total).isEqualTo(50);
      assertThat(table.rows).hasSize(50);
    } finally {
      callers.shutdownNow();
    }
  }

  /**
   * O pior caso com várias instâncias: todas contam a tabela no mesmo instante e, com essa contagem
   * quase vencida, criam tudo o que o teto por minuto deixa. O excesso é de um teto por minuto para
   * cada instância além de uma, e nunca mais, com qualquer número de linhas no começo.
   */
  @ParameterizedTest
  @CsvSource({"1, 0", "2, 10", "3, 20"})
  void excessIsOneMinuteCeilingForEachInstanceBeyondTheFirst(int instances, int worstExcess) {
    int ceiling = 100;
    int perMinute = 10;
    int worst = 0;
    for (int before = 0; before <= ceiling; before++) {
      table.rows.clear();
      for (int i = 0; i < before; i++) {
        table.create(key(i), clock.instant().plusSeconds(120));
      }
      List<NewKeyRateCeiling> nodes = new ArrayList<>();
      for (int node = 0; node < instances; node++) {
        BucketCeiling rows = new BucketCeiling(table, ceiling, clock);
        nodes.add(new NewKeyRateCeiling(table::contains, perMinute, clock, rows::reserve));
      }
      // A primeira chave de cada uma faz a contagem, antes de qualquer linha nova existir.
      List<byte[]> admitted = new ArrayList<>();
      for (int node = 0; node < instances; node++) {
        byte[] first = key(1_000 * (node + 1));
        if (nodes.get(node).admits(first)) {
          admitted.add(first);
        }
      }
      admitted.forEach(first -> table.create(first, clock.instant().plusSeconds(120)));

      clock.advance(BucketCeiling.RECOUNT.minusNanos(1));
      for (int node = 0; node < instances; node++) {
        createUpTo(nodes.get(node), 1_000 * (node + 1) + 1, 1_000 * (node + 1) + 200);
      }
      worst = Math.max(worst, table.rows.size() - ceiling);

      if (table.rows.size() >= ceiling) {
        clock.advance(Duration.ofNanos(1));
        assertThat(createUpTo(nodes.getFirst(), 20_000, 20_200)).isZero();
      }
      clock.advance(Duration.ofMinutes(3));
    }

    assertThat(worst).isEqualTo(worstExcess);
  }

  /** A linha aceita e ainda não gravada na hora da contagem não entra nela. */
  @Test
  void creationInFlightAtTheRecountIsNotCounted() {
    BucketCeiling ceiling = new BucketCeiling(table, 1, clock);
    assertThat(ceiling.admits(key(1))).isTrue();
    assertThat(ceiling.admits(key(2))).isFalse();

    clock.advance(BucketCeiling.RECOUNT);
    assertThat(ceiling.admits(key(2))).isTrue();
    table.create(key(1), clock.instant().plusSeconds(60));
    table.create(key(2), clock.instant().plusSeconds(60));

    clock.advance(BucketCeiling.RECOUNT);
    assertThat(ceiling.admits(key(3))).isFalse();
  }

  /** Quem o teto por minuto recusa não conta na tabela, e quem a tabela recusa não gasta minuto. */
  @Test
  void refusalOfOneCeilingTakesNoRoomFromTheOther() {
    BucketCeiling rows = new BucketCeiling(table, 5, clock);
    NewKeyRateCeiling both = new NewKeyRateCeiling(table::contains, 3, clock, rows::reserve);
    assertThat(createUpTo(both, 0, 50)).isEqualTo(3);
    assertThat(rows.reserve()).isTrue();
    assertThat(rows.reserve()).isTrue();
    assertThat(rows.reserve()).isFalse();

    // Um minuto depois as três seguem válidas, e a tabela só tem lugar para mais duas.
    table.rows.replaceAll((key, expiresAt) -> expiresAt.plusSeconds(600));
    clock.advance(Duration.ofMinutes(1));
    assertThat(createUpTo(both, 100, 150)).isEqualTo(2);
    assertThat(both.admits(key(0))).isTrue();

    // As recusas pela tabela não gastaram o terceiro lugar do minuto.
    table.rows.clear();
    clock.advance(BucketCeiling.RECOUNT);
    assertThat(createUpTo(both, 200, 250)).isEqualTo(1);
  }

  @Test
  void ceilingBelowOneIsRefused() {
    assertThatThrownBy(() -> new BucketCeiling(table, 0, clock))
        .hasMessage("rate limit bucket ceiling must be at least 1");
  }

  /** Cria a linha de cada chave aceita, como o consumo faz, e diz quantas passaram. */
  private int createUpTo(BucketAdmission ceiling, int from, int to) {
    int admitted = 0;
    for (int i = from; i < to; i++) {
      if (ceiling.admits(key(i))) {
        table.create(key(i), clock.instant().plusSeconds(60));
        admitted++;
      }
    }
    return admitted;
  }

  private static byte[] key(int i) {
    byte[] key = new byte[32];
    key[0] = (byte) (i >> 8);
    key[1] = (byte) i;
    return key;
  }

  private static final class MemoryTable implements BucketTable {

    private final Map<String, Instant> rows = new ConcurrentHashMap<>();
    private final AtomicInteger counts = new AtomicInteger();
    private volatile boolean failCount;

    void create(byte[] key, Instant expiresAt) {
      rows.put(HexFormat.of().formatHex(key), expiresAt);
    }

    @Override
    public boolean contains(byte[] key) {
      return rows.containsKey(HexFormat.of().formatHex(key));
    }

    @Override
    public int countUpTo(int limit) {
      counts.incrementAndGet();
      if (failCount) {
        throw new IllegalStateException("count failed");
      }
      return Math.min(limit, rows.size());
    }

    @Override
    public int deleteExpired(Instant now, int limit) {
      List<String> expired =
          rows.entrySet().stream()
              .filter(row -> row.getValue().isBefore(now))
              .map(Map.Entry::getKey)
              .limit(limit)
              .toList();
      expired.forEach(rows::remove);
      return expired.size();
    }
  }
}
