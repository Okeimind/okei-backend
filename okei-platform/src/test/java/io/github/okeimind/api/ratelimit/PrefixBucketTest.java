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

/**
 * O balde por bloco de 48 bits, com os limitadores da configuração de produção, a tabela em memória
 * e o teto de linhas novas em 2 no IPv6 e em 1 no IPv4. Acima do teto, as redes de 64 bits de um
 * bloco dividem um balde de 16 vezes a cota da classe, blocos vizinhos têm baldes diferentes, nada
 * disso cria linha, e o IPv4 e a rede que já tem linha seguem como antes.
 */
class PrefixBucketTest {

  private static final int CEILING = 2;
  private static final int FACTOR = 16;

  /** O bloco que ocupa o teto de linhas novas. */
  private static final String FIRST = "2001:db8:1";

  /** Dois blocos que só diferem no 48º bit. */
  private static final String BLOCK = "2001:db8:10";

  private static final String NEIGHBOR = "2001:db8:11";

  private final MemoryLimiters limiters = new MemoryLimiters(ceilings());

  private static Map<String, String> ceilings() {
    Map<String, String> properties = new HashMap<>();
    for (BucketClass each : MemoryLimiters.BY_ADDRESS) {
      properties.put(property(each, "max-new-buckets-per-minute.ipv6"), "" + CEILING);
      properties.put(property(each, "max-new-buckets-per-minute.ipv4"), "1");
    }
    return properties;
  }

  @AfterEach
  void close() {
    limiters.close();
  }

  @ParameterizedTest
  @FieldSource("io.github.okeimind.api.ratelimit.MemoryLimiters#BY_ADDRESS")
  void networksOfABlockShareSixteenTimesTheQuotaOfTheClass(BucketClass bucketClass) {
    int quota = FACTOR * perMinute(bucketClass);
    Duration token = Duration.ofMinutes(1).dividedBy(quota);
    exhaustTheCeiling(bucketClass);

    // Cada requisição vem de uma rede de 64 bits diferente, como os aparelhos de uma operadora.
    assertThat(limiters.passed(bucketClass, BLOCK, quota)).isEqualTo(quota);
    assertThat(limiters.consume(bucketClass, network(BLOCK, quota))).contains(token);
    assertThat(limiters.consume(bucketClass, network(BLOCK, 0))).contains(token);

    limiters.clock.advance(token);
    assertThat(limiters.consume(bucketClass, network(BLOCK, 1))).isEmpty();
    assertThat(limiters.consume(bucketClass, network(BLOCK, 2))).contains(token);

    limiters.clock.advance(Duration.ofSeconds(30));
    assertThat(limiters.passed(bucketClass, BLOCK, quota)).isEqualTo(quota / 2);
    assertThat(limiters.rows).hasSize(CEILING);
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

  /** A rede com linha segue no balde dela, com o bloco esgotado, e não gasta do balde do bloco. */
  @ParameterizedTest
  @FieldSource("io.github.okeimind.api.ratelimit.MemoryLimiters#BY_ADDRESS")
  void aNetworkWithARowStaysInItsOwnBucket(BucketClass bucketClass) {
    int perMinute = perMinute(bucketClass);
    int quota = FACTOR * perMinute;
    String known = network(FIRST, 0);
    exhaustTheCeiling(bucketClass);
    for (int i = 1; i < perMinute; i++) {
      assertThat(limiters.consume(bucketClass, known)).as("known %d", i + 1).isEmpty();
    }
    assertThat(limiters.consume(bucketClass, known))
        .contains(Duration.ofMinutes(1).dividedBy(perMinute));

    // As redes de 2 em diante: o balde do bloco ainda está cheio.
    int passed = 0;
    for (int i = CEILING; i < CEILING + quota + 10; i++) {
      passed += limiters.consume(bucketClass, network(FIRST, i)).isEmpty() ? 1 : 0;
    }
    assertThat(passed).isEqualTo(quota);
    // A outra rede com linha ainda tem o que não gastou.
    assertThat(limiters.consume(bucketClass, network(FIRST, 1))).isEmpty();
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

  private void exhaustTheCeiling(BucketClass bucketClass) {
    int rows = limiters.rows.size();
    assertThat(limiters.passed(bucketClass, FIRST, CEILING)).isEqualTo(CEILING);
    assertThat(limiters.rows).hasSize(rows + CEILING);
  }
}
