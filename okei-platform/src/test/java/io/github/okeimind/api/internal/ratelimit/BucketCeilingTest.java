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

/**
 * Teto de linhas de uma classe, sobre uma tabela em memória: a chave nova passa até o teto e nunca
 * além dele, também com chamadas simultâneas; a que já tem linha passa sempre; a tabela é contada
 * no máximo uma vez por segundo; no teto, as linhas vencidas saem; e a contagem que falha vale como
 * teto cheio.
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

  @Test
  void ceilingBelowOneIsRefused() {
    assertThatThrownBy(() -> new BucketCeiling(table, 0, clock))
        .hasMessage("rate limit bucket ceiling must be at least 1");
  }

  /** Cria a linha de cada chave aceita, como o consumo faz, e diz quantas passaram. */
  private int createUpTo(BucketCeiling ceiling, int from, int to) {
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
