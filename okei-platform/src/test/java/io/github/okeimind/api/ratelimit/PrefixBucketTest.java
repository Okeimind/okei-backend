package io.github.okeimind.api.ratelimit;

import static io.github.okeimind.api.ratelimit.MemoryLimiters.network;
import static io.github.okeimind.api.ratelimit.MemoryLimiters.perMinute;
import static io.github.okeimind.api.ratelimit.MemoryLimiters.property;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.api.ratelimit.BucketClass.WhenFull;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.FieldSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * O balde por bloco de 48 bits, com os limitadores da configuração de produção e a tabela em
 * memória. Toda requisição IPv6 precisa de uma ficha da rede dela e de uma do bloco, com linha ou
 * sem linha, com o banco decidindo ou não, e a recusa de um balde não gasta a ficha do outro. O
 * bloco vale 64 vezes a cota da classe no padrão; nos casos que não são sobre esse número o fator é
 * 4, e o teto de linhas novas, 2 no IPv6 e 1 no IPv4.
 */
class PrefixBucketTest {

  private static final int CEILING = 2;
  private static final int DEFAULT_FACTOR = 64;
  private static final int FACTOR = 4;

  /** O bloco que ocupa o teto de linhas novas. */
  private static final String FIRST = "2001:db8:1";

  /** Dois blocos que só diferem no 48º bit. */
  private static final String BLOCK = "2001:db8:10";

  private static final String NEIGHBOR = "2001:db8:11";

  private final MemoryLimiters limiters = new MemoryLimiters(withFactor(ceilings()));

  private static Map<String, String> ceilings() {
    Map<String, String> properties = new HashMap<>();
    for (BucketClass each : MemoryLimiters.BY_ADDRESS) {
      properties.put(property(each, "max-new-buckets-per-minute.ipv6"), "" + CEILING);
      properties.put(property(each, "max-new-buckets-per-minute.ipv4"), "1");
    }
    return properties;
  }

  private static Map<String, String> withFactor(Map<String, String> properties) {
    Map<String, String> all = new HashMap<>(properties);
    all.put("okei.ratelimit.prefix-bucket-factor", "" + FACTOR);
    return all;
  }

  @AfterEach
  void close() {
    limiters.close();
  }

  @ParameterizedTest
  @FieldSource("io.github.okeimind.api.ratelimit.MemoryLimiters#BY_ADDRESS")
  void networksOfABlockShareSixtyFourTimesTheQuotaOfTheClass(BucketClass bucketClass) {
    int quota = DEFAULT_FACTOR * perMinute(bucketClass);
    Duration token = Duration.ofMinutes(1).dividedBy(quota);
    try (MemoryLimiters defaults = new MemoryLimiters(ceilings())) {
      assertThat(defaults.passed(bucketClass, FIRST, CEILING)).isEqualTo(CEILING);

      // Cada requisição vem de uma rede de 64 bits diferente, como os aparelhos de uma operadora.
      assertThat(defaults.passed(bucketClass, BLOCK, quota)).isEqualTo(quota);
      assertThat(defaults.consume(bucketClass, network(BLOCK, quota))).contains(token);
      assertThat(defaults.consume(bucketClass, network(BLOCK, 0))).contains(token);

      defaults.clock.advance(token);
      assertThat(defaults.consume(bucketClass, network(BLOCK, 1))).isEmpty();
      assertThat(defaults.consume(bucketClass, network(BLOCK, 2))).contains(token);

      defaults.clock.advance(Duration.ofSeconds(30));
      assertThat(defaults.passed(bucketClass, BLOCK, quota)).isEqualTo(quota / 2);
      assertThat(defaults.rows).hasSize(CEILING);
    }
  }

  /**
   * As redes com linha não somam as cotas delas: o bloco tem a mesma cota em cada minuto, com cada
   * vez mais linhas, e com o banco fora do ar também.
   */
  @ParameterizedTest
  @FieldSource("io.github.okeimind.api.ratelimit.MemoryLimiters#BY_ADDRESS")
  void aBlockFullOfRowsHasTheQuotaOfTheBlockInEveryMinute(BucketClass bucketClass) {
    int perMinute = perMinute(bucketClass);
    int quota = FACTOR * perMinute;
    for (boolean down : new boolean[] {false, true}) {
      try (MemoryLimiters open = new MemoryLimiters(withFactor(Map.of()))) {
        open.down = down;
        for (int minute = 0; minute < 3; minute++) {
          int passed = 0;
          for (int i = 0; i < 3 * FACTOR; i++) {
            passed += passedByOne(open, bucketClass, network(BLOCK, i + 10 * minute), perMinute);
          }
          assertThat(passed).as("minute %d, store down %s", minute, down).isEqualTo(quota);
          open.clock.advance(Duration.ofMinutes(1));
        }
      }
    }
  }

  /**
   * O ataque que somava as cotas das redes: 50 linhas novas por minuto e, em cada minuto, todas as
   * redes com linha usando a cota inteira, mais outras sem linha.
   */
  @Test
  void fiftyNewRowsPerMinuteNeverAddUpToMoreThanTheQuotaOfTheBlock() {
    int perMinute = perMinute(BucketClass.PUBLIC_SIGN);
    Map<String, String> fifty =
        Map.of(property(BucketClass.PUBLIC_SIGN, "max-new-buckets-per-minute.ipv6"), "50");
    try (MemoryLimiters defaults = new MemoryLimiters(fifty)) {
      for (int minute = 1; minute <= 5; minute++) {
        int passed = 0;
        for (int round = 0; round < perMinute; round++) {
          passed += defaults.passed(BucketClass.PUBLIC_SIGN, BLOCK, 50 * minute + 50);
        }
        assertThat(passed).as("minute %d", minute).isEqualTo(1_920);
        defaults.clock.advance(Duration.ofMinutes(1));
      }
    }
  }

  /** Sem o banco, 4.000 requisições de redes diferentes não passam da cota do bloco. */
  @Test
  void fourThousandRequestsWithTheStoreDownStayWithinTheQuotaOfTheBlock() {
    try (MemoryLimiters defaults = new MemoryLimiters(Map.of())) {
      defaults.down = true;

      assertThat(defaults.passed(BucketClass.PUBLIC_SIGN, BLOCK, 4_000)).isEqualTo(1_920);
    }
  }

  /** Com o banco fora do ar e o mapa local cheio, a página de assinatura não fica sem limite. */
  @ParameterizedTest
  @FieldSource("io.github.okeimind.api.ratelimit.MemoryLimiters#BY_ADDRESS")
  void theBlockStillLimitsWithTheStoreDownAndTheLocalMapFull(BucketClass bucketClass) {
    int perMinute = perMinute(bucketClass);
    Map<String, String> oneKey = Map.of(property(bucketClass, "local-max-keys"), "1");
    try (MemoryLimiters degraded = new MemoryLimiters(withFactor(oneKey))) {
      degraded.down = true;
      assertThat(degraded.consume(bucketClass, network(NEIGHBOR, 0))).isEmpty();

      assertThat(degraded.passed(bucketClass, BLOCK, 10 * perMinute))
          .isEqualTo(bucketClass.whenFull() == WhenFull.OVERFLOW ? perMinute : FACTOR * perMinute);
    }
  }

  /** O bloco de quem ataca não gasta do vizinho, e o vizinho não gasta do dele. */
  @ParameterizedTest
  @FieldSource("io.github.okeimind.api.ratelimit.MemoryLimiters#BY_ADDRESS")
  void anExhaustedBlockTakesNothingFromItsNeighbor(BucketClass bucketClass) {
    int quota = FACTOR * perMinute(bucketClass);
    exhaustTheCeiling(bucketClass);
    assertThat(limiters.passed(bucketClass, BLOCK, 1_100)).isEqualTo(quota);

    assertThat(limiters.passed(bucketClass, NEIGHBOR, quota)).isEqualTo(quota);

    assertThat(limiters.consume(bucketClass, network(NEIGHBOR, 0))).isPresent();
    assertThat(limiters.consume(bucketClass, network(BLOCK, 0))).isPresent();
  }

  /** Esgotar um bloco numa classe não muda a decisão dele nas outras. */
  @ParameterizedTest
  @FieldSource("io.github.okeimind.api.ratelimit.MemoryLimiters#BY_ADDRESS")
  void anExhaustedBlockKeepsItsBucketInTheOtherClasses(BucketClass exhausted) {
    MemoryLimiters.BY_ADDRESS.forEach(this::exhaustTheCeiling);
    limiters.passed(exhausted, BLOCK, FACTOR * perMinute(exhausted) + 1);
    assertThat(limiters.consume(exhausted, network(BLOCK, 0))).isPresent();

    for (BucketClass other : MemoryLimiters.BY_ADDRESS) {
      if (other != exhausted) {
        int quota = FACTOR * perMinute(other);
        assertThat(limiters.passed(other, BLOCK, quota + 1)).as(other.name()).isEqualTo(quota);
      }
    }
  }

  /**
   * A rede continua com a cota dela dentro do bloco, com a espera da classe, e as recusas dela não
   * gastam do bloco: o resto dele é das outras redes.
   */
  @ParameterizedTest
  @FieldSource("io.github.okeimind.api.ratelimit.MemoryLimiters#BY_ADDRESS")
  void refusalsOfANetworkCostNothingToTheBlock(BucketClass bucketClass) {
    int perMinute = perMinute(bucketClass);
    for (boolean down : new boolean[] {false, true}) {
      try (MemoryLimiters open = new MemoryLimiters(withFactor(Map.of()))) {
        open.down = down;
        String attacker = network(BLOCK, 0);
        assertThat(passedByOne(open, bucketClass, attacker, 1_000)).isEqualTo(perMinute);
        assertThat(open.consume(bucketClass, attacker))
            .contains(Duration.ofMinutes(1).dividedBy(perMinute));

        int others = 0;
        for (int i = 1; i <= FACTOR * perMinute; i++) {
          others += open.consume(bucketClass, network(BLOCK, i)).isEmpty() ? 1 : 0;
        }
        assertThat(others).as("store down %s", down).isEqualTo((FACTOR - 1) * perMinute);
      }
    }
  }

  /** O bloco esgotado recusa a rede com linha sem consultar o banco nem gastar a ficha dela. */
  @ParameterizedTest
  @FieldSource("io.github.okeimind.api.ratelimit.MemoryLimiters#BY_ADDRESS")
  void refusalsOfTheBlockCostNothingToTheNetworkAndNeverReachTheStore(BucketClass bucketClass) {
    int quota = FACTOR * perMinute(bucketClass);
    exhaustTheCeiling(bucketClass);
    String known = network(FIRST, 0);
    int passed = 0;
    for (int i = CEILING; i < CEILING + quota; i++) {
      passed += limiters.consume(bucketClass, network(FIRST, i)).isEmpty() ? 1 : 0;
    }
    assertThat(passed).isEqualTo(quota - CEILING);

    Map<String, byte[]> rows = new HashMap<>(limiters.rows);
    int calls = limiters.storeCalls.get();
    for (int i = 0; i < 50; i++) {
      assertThat(limiters.consume(bucketClass, known))
          .contains(Duration.ofMinutes(1).dividedBy(quota));
    }

    assertThat(limiters.storeCalls).hasValue(calls);
    assertThat(limiters.rows).containsExactlyInAnyOrderEntriesOf(rows);
    assertThat(limiters.decisions(bucketClass, "prefix_refused")).isEqualTo(50 + CEILING);
  }

  /** Com os dois baldes vazios, a espera é a maior, a da rede. */
  @ParameterizedTest
  @FieldSource("io.github.okeimind.api.ratelimit.MemoryLimiters#BY_ADDRESS")
  void withBothBucketsEmptyTheWaitIsTheLongest(BucketClass bucketClass) {
    int perMinute = perMinute(bucketClass);
    for (boolean down : new boolean[] {false, true}) {
      try (MemoryLimiters open = new MemoryLimiters(withFactor(Map.of()))) {
        open.down = down;
        for (int i = 0; i < FACTOR; i++) {
          assertThat(passedByOne(open, bucketClass, network(BLOCK, i), perMinute))
              .isEqualTo(perMinute);
        }

        assertThat(open.consume(bucketClass, network(BLOCK, 0)))
            .as("both empty, store down %s", down)
            .contains(Duration.ofMinutes(1).dividedBy(perMinute));
        assertThat(open.consume(bucketClass, network(BLOCK, FACTOR)))
            .as("only the block empty, store down %s", down)
            .contains(Duration.ofMinutes(1).dividedBy(FACTOR * perMinute));
      }
    }
  }

  /**
   * A rede sem linha tem a cota da classe, e não a do bloco, e as recusas dela não gastam do bloco:
   * o resto dele é das outras redes.
   */
  @ParameterizedTest
  @FieldSource("io.github.okeimind.api.ratelimit.MemoryLimiters#BY_ADDRESS")
  void aNetworkWithoutARowHasTheQuotaOfTheClass(BucketClass bucketClass) {
    int perMinute = perMinute(bucketClass);
    Duration token = Duration.ofMinutes(1).dividedBy(perMinute);
    exhaustTheCeiling(bucketClass);
    String single = network(BLOCK, 0);

    assertThat(passedByOne(limiters, bucketClass, single, 300)).isEqualTo(perMinute);
    assertThat(limiters.consume(bucketClass, single)).contains(token);

    int others = 0;
    for (int i = 1; i <= FACTOR * perMinute; i++) {
      others += limiters.consume(bucketClass, network(BLOCK, i)).isEmpty() ? 1 : 0;
    }
    assertThat(others).isEqualTo((FACTOR - 1) * perMinute);
    assertThat(limiters.decisions(bucketClass, "prefix_bucket")).isEqualTo(FACTOR * perMinute);

    limiters.clock.advance(token);
    assertThat(limiters.consume(bucketClass, single)).isEmpty();
    assertThat(limiters.consume(bucketClass, single)).contains(token);
    assertThat(limiters.rows).hasSize(CEILING);
  }

  /**
   * No fator padrão, um aparelho sem linha não tira nada do vizinho de bloco que tem linha. Já 64
   * aparelhos, cada um com a cota da classe, esvaziam o bloco, e o vizinho é recusado.
   */
  @ParameterizedTest
  @FieldSource("io.github.okeimind.api.ratelimit.MemoryLimiters#BY_ADDRESS")
  void oneDeviceCannotEmptyTheBlockAndSixtyFourCan(BucketClass bucketClass) {
    int perMinute = perMinute(bucketClass);
    Map<String, String> oneRow =
        Map.of(property(bucketClass, "max-new-buckets-per-minute.ipv6"), "1");
    for (int devices : new int[] {1, 64}) {
      try (MemoryLimiters defaults = new MemoryLimiters(oneRow)) {
        String neighbor = network(BLOCK, 0);
        assertThat(defaults.consume(bucketClass, neighbor)).isEmpty();

        int passed = 0;
        for (int i = 1; i <= devices; i++) {
          passed += passedByOne(defaults, bucketClass, network(BLOCK, i), 2_000 / devices);
        }

        assertThat(passed).isEqualTo(devices == 1 ? perMinute : 64 * perMinute - 1);
        assertThat(passedByOne(defaults, bucketClass, neighbor, perMinute - 1))
            .as("neighbor of %d devices", devices)
            .isEqualTo(devices == 1 ? perMinute - 1 : 0);
        assertThat(defaults.rows).hasSize(1);
      }
    }
  }

  /** As recusas do bloco não gastam a ficha que a rede sem linha ainda tem. */
  @ParameterizedTest
  @FieldSource("io.github.okeimind.api.ratelimit.MemoryLimiters#BY_ADDRESS")
  void refusalsOfTheBlockCostNothingToANetworkWithoutARow(BucketClass bucketClass) {
    int perMinute = perMinute(bucketClass);
    Duration token = Duration.ofMinutes(1).dividedBy(FACTOR * perMinute);
    exhaustTheCeiling(bucketClass);
    String single = network(BLOCK, 0);
    assertThat(passedByOne(limiters, bucketClass, single, perMinute - 1)).isEqualTo(perMinute - 1);
    for (int i = 1; i <= FACTOR * perMinute; i++) {
      limiters.consume(bucketClass, network(BLOCK, i));
    }

    for (int i = 0; i < 50; i++) {
      assertThat(limiters.consume(bucketClass, single)).contains(token);
    }

    limiters.clock.advance(token);
    assertThat(limiters.consume(bucketClass, single)).as("the last token").isEmpty();
    limiters.clock.advance(token);
    assertThat(limiters.consume(bucketClass, single)).as("no token left").isPresent();
  }

  /**
   * O que a rede gastou sem o banco não aumenta a espera do bloco depois que ele volta. Quando quem
   * recusa é o balde local da rede, a espera é a dele, até a janela inteira.
   */
  @ParameterizedTest
  @FieldSource("io.github.okeimind.api.ratelimit.MemoryLimiters#BY_ADDRESS")
  void afterTheStoreReturnsTheWaitIsStillOneTokenOfTheNetwork(BucketClass bucketClass) {
    int perMinute = perMinute(bucketClass);
    String known = network(BLOCK, 0);
    try (MemoryLimiters open = new MemoryLimiters(withFactor(Map.of()))) {
      open.down = true;
      assertThat(passedByOne(open, bucketClass, known, perMinute)).isEqualTo(perMinute);
      open.down = false;
      assertThat(passedByOne(open, bucketClass, known, perMinute)).isEqualTo(perMinute);
      open.down = true;
      assertThat(open.consume(bucketClass, known)).contains(Duration.ofMinutes(1));
      open.down = false;
      for (int i = 2; i < FACTOR; i++) {
        passedByOne(open, bucketClass, network(BLOCK, i), perMinute);
      }

      assertThat(open.consume(bucketClass, known))
          .contains(Duration.ofMinutes(1).dividedBy(perMinute));
      assertThat(open.decisions(bucketClass, "prefix_refused")).isEqualTo(1);
    }
  }

  /** O IPv4 novo acima do teto dele segue no destino da classe, sem bloco. */
  @ParameterizedTest
  @FieldSource("io.github.okeimind.api.ratelimit.MemoryLimiters#BY_ADDRESS")
  void aNewIpv4AboveItsCeilingKeepsTheDestinationOfTheClass(BucketClass bucketClass) {
    int perMinute = perMinute(bucketClass);
    limiters.consume(bucketClass, "203.0.113.1");

    int passed = 0;
    for (int i = 0; i < perMinute * 2; i++) {
      passed += limiters.consume(bucketClass, "198.51.100." + i).isEmpty() ? 1 : 0;
    }

    assertThat(passed)
        .isEqualTo(bucketClass.whenFull() == WhenFull.OVERFLOW ? perMinute : perMinute * 2);
    assertThat(limiters.decisions(bucketClass, "local_full")).isEqualTo(perMinute * 2);
    assertThat(limiters.decisions(bucketClass, "prefix_bucket")).isZero();
  }

  /**
   * Com o teto do IPv6 esgotado, cada IPv4 novo cria a linha dele, e o que passa da cota da classe
   * recebe 429 do próprio balde: nem sem limite, nem no balde de um bloco.
   */
  @ParameterizedTest
  @FieldSource("io.github.okeimind.api.ratelimit.MemoryLimiters#BY_ADDRESS")
  void anIpv4AboveTheQuotaOfTheClassIsRefusedByItsOwnBucket(BucketClass bucketClass) {
    int perMinute = perMinute(bucketClass);
    try (MemoryLimiters open =
        new MemoryLimiters(
            withFactor(Map.of(property(bucketClass, "max-new-buckets-per-minute.ipv6"), "1")))) {
      open.passed(bucketClass, BLOCK, FACTOR * perMinute);
      assertThat(open.consume(bucketClass, network(BLOCK, 1))).isPresent();

      for (int i = 0; i < 300; i++) {
        assertThat(open.consume(bucketClass, ipv4(i))).as("IPv4 %d", i + 1).isEmpty();
      }
      assertThat(open.rows).hasSize(1 + 300);

      for (int i = 1; i < perMinute; i++) {
        assertThat(open.consume(bucketClass, ipv4(0))).as("request %d", i + 1).isEmpty();
      }
      assertThat(open.consume(bucketClass, ipv4(0)))
          .contains(Duration.ofMinutes(1).dividedBy(perMinute));
      assertThat(open.consume(bucketClass, ipv4(1))).isEmpty();
      assertThat(open.decisions(bucketClass, "local_full")).isZero();
    }
  }

  /**
   * O bloco continua em 48 bits quando a rede do balde é igual a ele ou maior. A rede sem linha tem
   * então uma cota da classe para o bloco inteiro.
   */
  @ParameterizedTest
  @ValueSource(ints = {40, 48})
  void theBlockDoesNotFollowTheNetworkPrefix(int ipv6Prefix) {
    int perMinute = perMinute(BucketClass.PUBLIC_SIGN);
    try (MemoryLimiters wide =
        new MemoryLimiters(
            withFactor(
                Map.of(
                    "okei.ratelimit.ipv6-prefix",
                    "" + ipv6Prefix,
                    property(BucketClass.PUBLIC_SIGN, "max-new-buckets-per-minute.ipv6"),
                    "1")))) {
      wide.consume(BucketClass.PUBLIC_SIGN, network("2001:db8:1000", 0));

      assertThat(wide.passed(BucketClass.PUBLIC_SIGN, BLOCK, perMinute + 1)).isEqualTo(perMinute);
      // O bloco e o vizinho são da mesma rede de 40 bits.
      assertThat(wide.passed(BucketClass.PUBLIC_SIGN, NEIGHBOR, perMinute + 1))
          .isEqualTo(ipv6Prefix == 40 ? 0 : perMinute);
      assertThat(wide.rows).hasSize(1);
      assertThat(wide.blocksWithAtLeast(BucketClass.PUBLIC_SIGN, 1)).isEqualTo(3);
    }
  }

  /** A rede nova que cabe no teto cria a linha e tem o balde da classe, também um minuto depois. */
  @Test
  void aNewNetworkWithinTheCeilingStillCreatesItsRow() {
    exhaustTheCeiling(BucketClass.PUBLIC_SIGN);
    limiters.passed(BucketClass.PUBLIC_SIGN, BLOCK, 10);
    assertThat(limiters.rows).hasSize(CEILING);

    limiters.clock.advance(Duration.ofMinutes(1));

    assertThat(limiters.consume(BucketClass.PUBLIC_SIGN, network(BLOCK, 0))).isEmpty();
    assertThat(limiters.rows).hasSize(CEILING + 1);
    assertThat(limiters.decisions(BucketClass.PUBLIC_SIGN, "prefix_bucket")).isEqualTo(10);
  }

  /** Quantas de {@code requests} requisições do mesmo endereço passam. */
  private static int passedByOne(
      MemoryLimiters limiters, BucketClass bucketClass, String address, int requests) {
    int passed = 0;
    for (int i = 0; i < requests; i++) {
      passed += limiters.consume(bucketClass, address).isEmpty() ? 1 : 0;
    }
    return passed;
  }

  private static String ipv4(int i) {
    return (i < 250 ? "198.51.100." : "203.0.113.") + (1 + i % 250);
  }

  private void exhaustTheCeiling(BucketClass bucketClass) {
    int rows = limiters.rows.size();
    assertThat(limiters.passed(bucketClass, FIRST, CEILING)).isEqualTo(CEILING);
    assertThat(limiters.rows).hasSize(rows + CEILING);
  }
}
