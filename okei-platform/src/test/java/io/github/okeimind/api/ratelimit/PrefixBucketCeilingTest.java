package io.github.okeimind.api.ratelimit;

import static io.github.okeimind.api.ratelimit.MemoryLimiters.block;
import static io.github.okeimind.api.ratelimit.MemoryLimiters.network;
import static io.github.okeimind.api.ratelimit.MemoryLimiters.perMinute;
import static io.github.okeimind.api.ratelimit.MemoryLimiters.property;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.api.internal.ratelimit.LocalBuckets;
import io.github.okeimind.api.ratelimit.BucketClass.WhenFull;
import java.net.InetAddress;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Consumer;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.FieldSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

/**
 * O teto do mapa de blocos: um bloco ocupa um lugar, qualquer que seja o número de redes dele; no
 * teto, o bloco novo não entra, e decide o balde da rede, com o destino da classe no lugar do bloco
 * se ela não tem linha; o bloco que o tempo encheu de novo sai e abre lugar. O valor fora do limite
 * recusa a subida sem aparecer na mensagem.
 */
class PrefixBucketCeilingTest {

  private static final int CEILING = 50;
  private static final int FACTOR = 4;

  @Test
  void networksOfABlockTakeOnePlace() {
    try (TestLimiters limiters = new TestLimiters()) {
      PrefixBuckets buckets = buckets(limiters, new PerMinutePolicy(480));

      for (int i = 0; i < 1_100; i++) {
        consume(buckets, network(block(0), i));
      }

      assertThat(buckets.size()).isEqualTo(1);
    }
  }

  @Test
  void theMapStopsAtTheCeilingAndRefilledBlocksLeaveIt() {
    try (TestLimiters limiters = new TestLimiters()) {
      PrefixBuckets buckets = buckets(limiters, new PerMinutePolicy(60));
      for (int i = 0; i < CEILING; i++) {
        assertThat(consume(buckets, network(block(i), 0))).isTrue();
      }
      for (int i = CEILING; i < CEILING + 1_000; i++) {
        assertThat(consume(buckets, network(block(i), 0))).as("block %d", i).isFalse();
      }
      assertThat(buckets.size()).isEqualTo(CEILING);

      // Uma ficha gasta de 60 por minuto volta em um segundo.
      limiters.clock.advance(Duration.ofMillis(999));
      assertThat(consume(buckets, network(block(CEILING), 0))).isFalse();
      limiters.clock.advance(Duration.ofMillis(1));
      assertThat(consume(buckets, network(block(CEILING), 0))).isTrue();
      assertThat(buckets.size()).isEqualTo(1);
    }
  }

  /** O teto de cada classe vem da propriedade dela, e encher uma não tira lugar de outra. */
  @ParameterizedTest
  @FieldSource("io.github.okeimind.api.ratelimit.MemoryLimiters#BY_ADDRESS")
  void withTheMapFullANewBlockHasTheDestinationOfTheClass(BucketClass bucketClass) {
    Map<String, String> properties = new HashMap<>();
    for (BucketClass each : MemoryLimiters.BY_ADDRESS) {
      properties.put(property(each, "max-new-buckets-per-minute.ipv6"), "1");
      properties.put(property(each, "prefix-bucket-max-keys"), "2");
    }
    properties.put(property(bucketClass, "prefix-bucket-max-keys"), "4");
    try (MemoryLimiters limiters = new MemoryLimiters(properties)) {
      // A única linha nova do minuto, que ocupa um lugar do mapa em cada classe.
      for (BucketClass each : MemoryLimiters.BY_ADDRESS) {
        limiters.consume(each, network(block(5_000), 0));
      }
      for (int i = 0; i < 3; i++) {
        assertThat(limiters.consume(bucketClass, network(block(i), 0))).isEmpty();
      }

      int perMinute = perMinute(bucketClass);
      int passed = 0;
      for (int i = 3; i < 3 + 1_000; i++) {
        passed += limiters.consume(bucketClass, network(block(i), 0)).isEmpty() ? 1 : 0;
      }

      boolean overflow = bucketClass.whenFull() == WhenFull.OVERFLOW;
      assertThat(passed).isEqualTo(overflow ? perMinute : 1_000);
      if (overflow) {
        assertThat(limiters.consume(bucketClass, network(block(3), 0)))
            .contains(Duration.ofMinutes(1).dividedBy(perMinute));
      }
      // Quem já está no mapa segue no balde do bloco.
      assertThat(limiters.consume(bucketClass, network(block(0), 1))).isEmpty();
      assertThat(limiters.decisions(bucketClass, "prefix_bucket")).isEqualTo(4);
      // O mapa das outras classes ainda tem o lugar dele.
      for (BucketClass other : MemoryLimiters.BY_ADDRESS) {
        if (other != bucketClass) {
          limiters.consume(other, network(block(0), 0));
          assertThat(limiters.decisions(other, "prefix_bucket")).as(other.name()).isEqualTo(1);
        }
      }

      limiters.clock.advance(Duration.ofMinutes(1).minusMillis(1));
      limiters.consume(bucketClass, network(block(2_000), 0));
      assertThat(limiters.decisions(bucketClass, "prefix_bucket")).isEqualTo(5);
    }
  }

  /**
   * A rede sem linha com cada mapa cheio, os dois ou nenhum. O balde sem lugar é trocado pelo
   * destino da classe, uma vez só, e o outro continua valendo.
   *
   * @param byOne quantas de dez cotas da classe passam de uma rede só
   * @param byMany quantas passam de redes diferentes do mesmo bloco
   */
  @ParameterizedTest(name = "{0}, local full {1}, blocks full {2}")
  @CsvSource(
      textBlock =
          """
          PUBLIC_TOKEN_OTP, false, false, 30, 120
          PUBLIC_TOKEN_OTP, false, true, 30, 300
          PUBLIC_TOKEN_OTP, true, false, 120, 120
          PUBLIC_TOKEN_OTP, true, true, 300, 300
          PUBLIC_SIGN, false, false, 30, 120
          PUBLIC_SIGN, false, true, 30, 300
          PUBLIC_SIGN, true, false, 120, 120
          PUBLIC_SIGN, true, true, 300, 300
          PUBLIC_VALIDATOR_CODE, false, false, 20, 80
          PUBLIC_VALIDATOR_CODE, false, true, 20, 20
          PUBLIC_VALIDATOR_CODE, true, false, 20, 20
          PUBLIC_VALIDATOR_CODE, true, true, 20, 20
          PUBLIC_VALIDATOR_FILE, false, false, 5, 20
          PUBLIC_VALIDATOR_FILE, false, true, 5, 5
          PUBLIC_VALIDATOR_FILE, true, false, 5, 5
          PUBLIC_VALIDATOR_FILE, true, true, 5, 5
          AUTH_FAILURE_IP, false, false, 30, 120
          AUTH_FAILURE_IP, false, true, 30, 30
          AUTH_FAILURE_IP, true, false, 30, 30
          AUTH_FAILURE_IP, true, true, 30, 30
          """)
  void aBucketWithoutPlaceIsReplacedByTheDestinationOfTheClass(
      BucketClass bucketClass, boolean localFull, boolean blocksFull, int byOne, int byMany) {
    int requests = 10 * perMinute(bucketClass);
    for (boolean many : new boolean[] {false, true}) {
      try (MemoryLimiters limiters =
          new MemoryLimiters(oneRow(bucketClass, localFull ? 1 : 1_000, blocksFull ? 1 : 100))) {
        // A única linha do minuto ocupa um lugar em cada mapa.
        limiters.consume(bucketClass, network(block(9), 0));

        int passed = 0;
        for (int i = 0; i < requests; i++) {
          String address = network(block(0), many ? i : 0);
          passed += limiters.consume(bucketClass, address).isEmpty() ? 1 : 0;
        }

        String each = "local full %s, blocks full %s, many %s";
        int expected = many ? byMany : byOne;
        assertThat(passed).as(each, localFull, blocksFull, many).isEqualTo(expected);
        double refused = limiters.decisions(bucketClass, "prefix_refused");
        assertThat(limiters.decisions(bucketClass, "local_full"))
            .as(each, localFull, blocksFull, many)
            .isEqualTo(localFull ? requests - refused : 0);
        assertThat(limiters.decisions(bucketClass, "prefix_full"))
            .isEqualTo(blocksFull ? requests : 0);
        assertThat(limiters.decisions(bucketClass, "prefix_bucket"))
            .isEqualTo(blocksFull ? 0 : passed);
      }
    }
  }

  private static Map<String, String> oneRow(BucketClass bucketClass, int localKeys, int blocks) {
    return Map.of(
        "okei.ratelimit.prefix-bucket-factor",
        "" + FACTOR,
        property(bucketClass, "max-new-buckets-per-minute.ipv6"),
        "1",
        property(bucketClass, "local-max-keys"),
        "" + localKeys,
        property(bucketClass, "prefix-bucket-max-keys"),
        "" + blocks);
  }

  /**
   * Com o mapa local cheio, o bloco quase vazio continua recusando a rede sem linha, e o que ele
   * recusa não gasta do transbordo: outro bloco fica com o resto.
   */
  @ParameterizedTest
  @FieldSource("io.github.okeimind.api.ratelimit.MemoryLimiters#BY_ADDRESS")
  void withTheLocalMapFullTheBlockStillHasToApprove(BucketClass bucketClass) {
    int perMinute = perMinute(bucketClass);
    Map<String, String> properties = new HashMap<>(oneRow(bucketClass, FACTOR, 100));
    properties.put(property(bucketClass, "max-new-buckets-per-minute.ipv6"), "" + FACTOR);
    try (MemoryLimiters limiters = new MemoryLimiters(properties)) {
      // Quatro redes com linha enchem o mapa local e deixam duas fichas no bloco.
      for (int i = 0; i < FACTOR * perMinute - 2; i++) {
        assertThat(limiters.consume(bucketClass, network(block(0), i % FACTOR))).isEmpty();
      }

      assertThat(passed(limiters, bucketClass, block(0), 50)).isEqualTo(2);
      assertThat(passed(limiters, bucketClass, block(1), 10 * perMinute))
          .isEqualTo(
              bucketClass.whenFull() == WhenFull.OVERFLOW ? perMinute - 2 : FACTOR * perMinute);
    }
  }

  /** Com o mapa local cheio, a recusa do transbordo não gasta do bloco das redes com linha. */
  @ParameterizedTest
  @FieldSource("io.github.okeimind.api.ratelimit.MemoryLimiters#BY_ADDRESS")
  void refusalsOfTheOverflowCostNothingToTheBlock(BucketClass bucketClass) {
    int perMinute = perMinute(bucketClass);
    Map<String, String> properties = new HashMap<>(oneRow(bucketClass, FACTOR, 100));
    properties.put(property(bucketClass, "max-new-buckets-per-minute.ipv6"), "" + FACTOR);
    try (MemoryLimiters limiters = new MemoryLimiters(properties)) {
      for (int i = 0; i < FACTOR; i++) {
        assertThat(limiters.consume(bucketClass, network(block(0), i))).isEmpty();
      }
      int withoutRow = passed(limiters, bucketClass, block(0), 10 * perMinute);

      int withRow = 0;
      for (int i = 0; i < FACTOR * perMinute; i++) {
        withRow += limiters.consume(bucketClass, network(block(0), i % FACTOR)).isEmpty() ? 1 : 0;
      }
      assertThat(withoutRow)
          .isEqualTo(
              bucketClass.whenFull() == WhenFull.OVERFLOW
                  ? perMinute
                  : FACTOR * perMinute - FACTOR);
      assertThat(FACTOR + withoutRow + withRow).isEqualTo(FACTOR * perMinute);
    }
  }

  /**
   * Com o mapa de blocos cheio, a recusa do transbordo não gasta nem prende a ficha da rede: um
   * pouco depois, com lugar para o bloco, a rede recusada só pelo transbordo tem a cota inteira.
   */
  @ParameterizedTest
  @FieldSource("io.github.okeimind.api.ratelimit.MemoryLimiters#BY_ADDRESS")
  void refusalsOfTheOverflowCostNothingToTheNetwork(BucketClass bucketClass) {
    int perMinute = perMinute(bucketClass);
    String single = network(block(0), 0);
    try (MemoryLimiters limiters = new MemoryLimiters(oneRow(bucketClass, 1_000, 1))) {
      limiters.consume(bucketClass, network(block(9), 0));
      passed(limiters, bucketClass, block(1), perMinute);
      int passed = 0;
      for (int i = 0; i < 50; i++) {
        passed += limiters.consume(bucketClass, single).isEmpty() ? 1 : 0;
      }
      boolean overflow = bucketClass.whenFull() == WhenFull.OVERFLOW;
      assertThat(passed).isEqualTo(overflow ? 0 : perMinute);

      limiters.clock.advance(Duration.ofMinutes(1).dividedBy(perMinute));
      int after = 0;
      for (int i = 0; i < 2 * perMinute; i++) {
        after += limiters.consume(bucketClass, single).isEmpty() ? 1 : 0;
      }
      assertThat(after).isEqualTo(overflow ? perMinute : 1);
      assertThat(limiters.rows).hasSize(1);
    }
  }

  /**
   * Com o mapa de blocos cheio, o balde local da rede continua recusando, e o que ele recusa não
   * gasta do transbordo: as outras redes ficam com o resto.
   */
  @ParameterizedTest
  @FieldSource("io.github.okeimind.api.ratelimit.MemoryLimiters#BY_ADDRESS")
  void withTheBlockMapFullTheNetworkStillHasToApprove(BucketClass bucketClass) {
    int perMinute = perMinute(bucketClass);
    String single = network(block(0), 0);
    try (MemoryLimiters limiters = new MemoryLimiters(oneRow(bucketClass, 1_000, 2))) {
      limiters.consume(bucketClass, network(block(9), 0));
      for (int i = 0; i < perMinute; i++) {
        assertThat(limiters.consume(bucketClass, single)).isEmpty();
      }
      // O bloco já encheu e sai do mapa; a rede só tem um quarto da cota.
      limiters.clock.advance(Duration.ofSeconds(60 / FACTOR));
      limiters.consume(bucketClass, network(block(7), 0));
      limiters.consume(bucketClass, network(block(8), 0));

      int passed = 0;
      for (int i = 0; i < 50; i++) {
        passed += limiters.consume(bucketClass, single).isEmpty() ? 1 : 0;
      }
      assertThat(passed).isEqualTo(perMinute / FACTOR);
      assertThat(limiters.decisions(bucketClass, "prefix_full")).isEqualTo(50);
      assertThat(passed(limiters, bucketClass, block(0), 10 * perMinute))
          .isEqualTo(
              bucketClass.whenFull() == WhenFull.OVERFLOW ? perMinute - passed : 10 * perMinute);
    }
  }

  /**
   * Com o banco fora do ar e o mapa local cheio, a rede com linha tem o destino da classe, e o
   * bloco dela continua valendo.
   */
  @ParameterizedTest
  @FieldSource("io.github.okeimind.api.ratelimit.MemoryLimiters#BY_ADDRESS")
  void withTheStoreDownAndTheLocalMapFullARowDoesNotHelp(BucketClass bucketClass) {
    int perMinute = perMinute(bucketClass);
    String known = network(block(0), 0);
    Map<String, String> properties = new HashMap<>(oneRow(bucketClass, 1, 100));
    properties.put(property(bucketClass, "max-new-buckets-per-minute.ipv6"), "2");
    try (MemoryLimiters limiters = new MemoryLimiters(properties)) {
      limiters.consume(bucketClass, known);
      // O balde dela encheu e saiu do mapa local; o de outra rede ocupa o lugar.
      limiters.clock.advance(Duration.ofMinutes(1));
      limiters.consume(bucketClass, network(block(1), 0));
      assertThat(limiters.rows).hasSize(2);
      limiters.down = true;

      int passed = 0;
      for (int i = 0; i < 10 * perMinute; i++) {
        passed += limiters.consume(bucketClass, known).isEmpty() ? 1 : 0;
      }
      assertThat(passed)
          .isEqualTo(bucketClass.whenFull() == WhenFull.OVERFLOW ? perMinute : FACTOR * perMinute);
    }
  }

  /** O saldo zero visto no banco ocupa o lugar da rede no mapa local até o balde encher. */
  @ParameterizedTest
  @FieldSource("io.github.okeimind.api.ratelimit.MemoryLimiters#BY_ADDRESS")
  void anEmptyBalanceSeenInTheStoreKeepsThePlaceForAMinute(BucketClass bucketClass) {
    String known = network(block(0), 0);
    try (MemoryLimiters limiters = new MemoryLimiters(oneRow(bucketClass, 1, 100))) {
      for (int i = 0; i < perMinute(bucketClass); i++) {
        assertThat(limiters.consume(bucketClass, known)).isEmpty();
      }
      assertThat(limiters.consume(bucketClass, known)).isPresent();

      limiters.clock.advance(Duration.ofMinutes(1).minusMillis(1));
      assertThat(limiters.consume(bucketClass, network(block(1), 0))).isEmpty();
      assertThat(limiters.decisions(bucketClass, "local_full")).isEqualTo(1);
    }
  }

  /** Quantas de {@code requests} passam, cada uma de uma rede do bloco sem linha e sem balde. */
  private static int passed(
      MemoryLimiters limiters, BucketClass bucketClass, String block, int requests) {
    int passed = 0;
    for (int i = 0; i < requests; i++) {
      passed += limiters.consume(bucketClass, network(block, 100 + i)).isEmpty() ? 1 : 0;
    }
    return passed;
  }

  /** Sem lugar para o bloco, a rede com linha segue só no balde dela. */
  @ParameterizedTest
  @FieldSource("io.github.okeimind.api.ratelimit.MemoryLimiters#BY_ADDRESS")
  void withTheMapFullANetworkWithARowHasOnlyItsOwnBucket(BucketClass bucketClass) {
    int perMinute = perMinute(bucketClass);
    String known = network(block(1), 0);
    try (MemoryLimiters limiters =
        new MemoryLimiters(Map.of(property(bucketClass, "prefix-bucket-max-keys"), "1"))) {
      limiters.consume(bucketClass, known);
      limiters.clock.advance(Duration.ofSeconds(30));
      limiters.consume(bucketClass, network(block(2), 0));

      for (int i = 0; i < perMinute; i++) {
        assertThat(limiters.consume(bucketClass, known)).as("request %d", i + 1).isEmpty();
      }
      assertThat(limiters.consume(bucketClass, known))
          .contains(Duration.ofMinutes(1).dividedBy(perMinute));
      assertThat(limiters.decisions(bucketClass, "prefix_full")).isEqualTo(perMinute + 1);
    }
  }

  /**
   * Com o mapa de blocos cheio, a rede com linha não gasta do transbordo: ele acaba com as redes
   * sem linha, e ela continua com a cota inteira do balde dela.
   */
  @ParameterizedTest
  @FieldSource("io.github.okeimind.api.ratelimit.MemoryLimiters#BY_ADDRESS")
  void withTheMapFullANetworkWithARowDoesNotNeedTheOverflow(BucketClass bucketClass) {
    int perMinute = perMinute(bucketClass);
    String known = network(block(0), 0);
    Map<String, String> properties = new HashMap<>(oneRow(bucketClass, 1_000, 1));
    properties.put(property(bucketClass, "max-new-buckets-per-minute.ipv6"), "2");
    try (MemoryLimiters limiters = new MemoryLimiters(properties)) {
      // O bloco de outra rede ocupa o único lugar do mapa, e a rede conhecida fica sem ele.
      limiters.consume(bucketClass, network(block(9), 0));
      assertThat(limiters.consume(bucketClass, known)).isEmpty();
      boolean overflow = bucketClass.whenFull() == WhenFull.OVERFLOW;
      assertThat(passed(limiters, bucketClass, block(1), 2 * perMinute))
          .isEqualTo(overflow ? perMinute : 2 * perMinute);

      for (int i = 1; i < perMinute; i++) {
        assertThat(limiters.consume(bucketClass, known)).as("request %d", i + 1).isEmpty();
      }
      assertThat(limiters.consume(bucketClass, known))
          .contains(Duration.ofMinutes(1).dividedBy(perMinute));
    }
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "public-routes.token-and-otp",
        "public-routes.sign",
        "public-routes.validate-by-code",
        "public-routes.validate-by-file",
        "auth-failures.per-ip"
      })
  void aCeilingBelowOneRefusesTheStart(String bucketClass) {
    String property = "okei.ratelimit." + bucketClass + ".prefix-bucket-max-keys";

    assertRefused(property, "-7731", "prefix-bucket-max-keys must be at least 1", bucketClass);
    assertRefused(property, "0", "prefix-bucket-max-keys must be at least 1", bucketClass);
    started(property, "1", start -> assertThat(start).isNull());
  }

  @Test
  void aFactorOutsideTheLimitsRefusesTheStart() {
    String property = "okei.ratelimit.prefix-bucket-factor";
    String message = "okei.ratelimit.prefix-bucket-factor must be from 1 to 1000";

    assertRefused(property, "0", message, "");
    assertRefused(property, "7731", message, "");
    started(property, "1", start -> assertThat(start).isNull());
    started(property, "1000", start -> assertThat(start).isNull());
  }

  /** O produto da classe pelo fator, até uma ficha por nanossegundo, também sem estourar o long. */
  @ParameterizedTest
  @FieldSource("io.github.okeimind.api.ratelimit.MemoryLimiters#BY_ADDRESS")
  void aBlockFasterThanATokenPerNanosecondRefusesTheStart(BucketClass bucketClass) {
    String property = property(bucketClass, "per-minute");
    String message =
        property + " times okei.ratelimit.prefix-bucket-factor must be at most 60000000000";

    assertRefused(property, "937500001", message, "");
    assertRefused(property, "9223372036854775807", message, "");
    started(property, "937500000", start -> assertThat(start).isNull());
  }

  /** No limite do produto o balde do bloco ainda decide. */
  @ParameterizedTest
  @FieldSource("io.github.okeimind.api.ratelimit.MemoryLimiters#BY_ADDRESS")
  void aBlockAtATokenPerNanosecondStillDecides(BucketClass bucketClass) {
    Map<String, String> properties =
        Map.of(
            property(bucketClass, "per-minute"), "937500000",
            property(bucketClass, "max-new-buckets-per-minute.ipv6"), "1");
    try (MemoryLimiters limiters = new MemoryLimiters(properties)) {
      assertThat(limiters.passed(bucketClass, block(0), 3)).isEqualTo(3);
      assertThat(limiters.decisions(bucketClass, "prefix_bucket")).isEqualTo(2);
    }
  }

  private static void assertRefused(
      String property, String value, String message, String bucketClass) {
    started(
        property,
        value,
        failure -> {
          assertThat(failure).isNotNull();
          StringBuilder messages = new StringBuilder();
          for (Throwable each = failure; each != null; each = each.getCause()) {
            messages.append(each.getMessage()).append('\n');
          }
          assertThat(messages.toString()).contains(message).contains(bucketClass);
          if (value.length() > 1) {
            assertThat(messages.toString()).doesNotContain(value);
          }
        });
  }

  private static void started(
      String property, String value, Consumer<@Nullable Throwable> failure) {
    new ApplicationContextRunner()
        .withUserConfiguration(OnlyTheProperties.class)
        .withPropertyValues(property + "=" + value)
        .run(context -> failure.accept(context.getStartupFailure()));
  }

  private static PrefixBuckets buckets(TestLimiters limiters, PerMinutePolicy policy) {
    return limiters.limiters.prefixes(limiters.keys, BucketClass.PUBLIC_SIGN, policy, CEILING);
  }

  /** Se havia lugar para o bloco no mapa; a ficha, quando há, é gasta. */
  private static boolean consume(PrefixBuckets buckets, String address) {
    LocalBuckets.Attempt attempt =
        buckets.reserve(ClientAddress.of(InetAddress.ofLiteral(address), 64), new byte[32]);
    if (attempt instanceof LocalBuckets.Held held) {
      held.spend();
    }
    return !(attempt instanceof LocalBuckets.NoPlace);
  }

  @Configuration(proxyBeanMethods = false)
  @EnableConfigurationProperties(AddressRateLimitProperties.class)
  static class OnlyTheProperties {}
}
