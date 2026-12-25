package io.github.okeimind.api.ratelimit;

import static io.github.okeimind.api.ratelimit.MemoryLimiters.network;
import static io.github.okeimind.api.ratelimit.MemoryLimiters.perMinute;
import static io.github.okeimind.api.ratelimit.MemoryLimiters.property;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Os dois baldes do IPv6 em corrida, com o relógio parado: o bloco nunca aprova mais do que a cota
 * dele, as recusas de um balde não gastam a ficha do outro, e a rede recusada pelo bloco não chega
 * ao armazenamento.
 */
class PrefixBucketRaceTest {

  private static final BucketClass SIGN = BucketClass.PUBLIC_SIGN;
  private static final String BLOCK = "2001:db8:10";
  private static final int FACTOR = 8;
  private static final int THREADS = 16;

  private final MemoryLimiters limiters =
      new MemoryLimiters(Map.of("okei.ratelimit.prefix-bucket-factor", "" + FACTOR));
  private final int quota = FACTOR * perMinute(SIGN);

  /**
   * Uma rede já esgotada insiste em oito linhas de execução enquanto as outras redes do bloco
   * chegam. Depois da corrida, o bloco tem exatamente o que as aprovadas não gastaram.
   */
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void theRefusalsOfANetworkGiveTheTokenOfTheBlockBack(boolean down) throws Exception {
    try (limiters) {
      limiters.down = down;
      String attacker = network(BLOCK, 0);
      for (int i = 0; i < perMinute(SIGN); i++) {
        assertThat(limiters.consume(SIGN, attacker)).isEmpty();
      }

      int passed =
          race(
              (thread, i) -> thread % 2 == 0 ? attacker : network(BLOCK, 1_000 + 100 * thread + i),
              15);

      assertThat(passed).isBetween(1, 8 * 15);
      int rest = quota - perMinute(SIGN) - passed;
      int after = 0;
      for (int i = 0; i < quota; i++) {
        after += limiters.consume(SIGN, network(BLOCK, 5_000 + i)).isEmpty() ? 1 : 0;
      }
      assertThat(after).isEqualTo(rest);
    }
  }

  /** Muito mais redes do que a cota, uma requisição de cada: só as aprovadas criam linha. */
  @Test
  void theBlockApprovesItsQuotaAndTheRefusedNetworksKeepTheirTokens() throws Exception {
    try (limiters) {
      int passed = race((thread, i) -> network(BLOCK, 100 * thread + i), 60);

      assertThat(passed).isEqualTo(quota);
      assertThat(limiters.rows).hasSize(quota);
      assertThat(limiters.decisions(SIGN, "prefix_refused")).isEqualTo(THREADS * 60 - quota);
    }
  }

  /** Uma rede sem linha em todas as linhas de execução: a cota da classe, e nada mais do bloco. */
  @Test
  void aNetworkWithoutARowApprovesItsQuotaAndTheBlockKeepsTheRest() throws Exception {
    try (limiters;
        MemoryLimiters noRow =
            new MemoryLimiters(
                Map.of(
                    "okei.ratelimit.prefix-bucket-factor",
                    "" + FACTOR,
                    property(SIGN, "max-new-buckets-per-minute.ipv6"),
                    "1"))) {
      assertThat(noRow.consume(SIGN, network("2001:db8:1", 0))).isEmpty();

      int passed = race(noRow, (thread, i) -> network(BLOCK, 0), 15);

      assertThat(passed).isEqualTo(perMinute(SIGN));
      int after = 0;
      for (int i = 0; i < quota; i++) {
        after += noRow.consume(SIGN, network(BLOCK, 5_000 + i)).isEmpty() ? 1 : 0;
      }
      assertThat(after).isEqualTo(quota - perMinute(SIGN));
      assertThat(noRow.rows).hasSize(1);
    }
  }

  private interface Address {
    String of(int thread, int i);
  }

  /** Quantas passam, com cada linha de execução fazendo {@code requests} requisições. */
  private int race(Address address, int requests) throws Exception {
    return race(limiters, address, requests);
  }

  private static int race(MemoryLimiters limiters, Address address, int requests) throws Exception {
    CountDownLatch start = new CountDownLatch(1);
    try (ExecutorService threads = Executors.newFixedThreadPool(THREADS)) {
      List<Future<Integer>> results = new ArrayList<>();
      for (int t = 0; t < THREADS; t++) {
        int thread = t;
        results.add(
            threads.submit(() -> {
              start.await();
              int passed = 0;
              for (int i = 0; i < requests; i++) {
                passed += limiters.consume(SIGN, address.of(thread, i)).isEmpty() ? 1 : 0;
              }
              return passed;
            }));
      }
      start.countDown();
      int passed = 0;
      for (Future<Integer> each : results) {
        passed += each.get(2, TimeUnit.MINUTES);
      }
      return passed;
    }
  }
}
