package io.github.okeimind.api.security;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * A operadora móvel, que dá uma rede de 64 bits a cada aparelho: com o teto de linhas novas cheio,
 * trezentos aparelhos novos do mesmo bloco passam, juntos, até 16 vezes a cota da classe, com ou
 * sem um ataque vindo de outro bloco.
 */
class PrefixBucketCarrierIT extends PrefixBucketTestBase {

  private static final String CARRIER = "2001:db8:ca44";

  /** O bloco vizinho do da operadora, que só difere no último bit. */
  private static final String ATTACKER = "2001:db8:ca45";

  private static final int DEVICES = 300;

  @BeforeEach
  void fillTheCeilingOfEachClass() {
    for (Route each : Route.values()) {
      assertThat(served(each, "2001:db8:1", CEILING)).isEqualTo(CEILING);
    }
  }

  @ParameterizedTest
  @EnumSource
  void devicesOfACarrierShareSixteenTimesTheQuota(Route route) {
    int quota = route.blockQuota();

    assertThat(served(route, CARRIER, DEVICES)).isEqualTo(Math.min(DEVICES, quota));

    int rest = Math.max(0, quota - DEVICES);
    for (int i = 0; i < rest; i++) {
      assertThat(served(route, network(CARRIER, i))).as("second round %d", i + 1).isTrue();
    }
    assertThat(served(route, network(CARRIER, 0))).isFalse();
    assertThat(served(route, network(CARRIER, DEVICES))).isFalse();
  }

  @ParameterizedTest
  @EnumSource
  void anAttackFromTheNeighborBlockTakesNothingFromTheCarrier(Route route) {
    int quota = route.blockQuota();
    assertThat(served(route, ATTACKER, ATTACK)).isEqualTo(quota);

    assertThat(served(route, CARRIER, DEVICES)).isEqualTo(Math.min(DEVICES, quota));
  }

  @ParameterizedTest
  @EnumSource
  void theCarrierTakesNothingFromTheNeighborBlock(Route route) {
    int quota = route.blockQuota();
    assertThat(served(route, CARRIER, quota + 1)).isEqualTo(quota);

    assertThat(served(route, ATTACKER, ATTACK)).isEqualTo(quota);
  }
}
