package io.github.okeimind.api.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.api.internal.ratelimit.BucketStateRepository.ClockTimeMeter;
import io.github.okeimind.shared.MutableClock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * A contagem de redes por bloco: cada nível conta uma vez por bloco e por minuto, perto do número
 * de redes, a mesma rede não conta de novo, e o número de blocos acompanhados tem teto. Os resumos
 * vêm de um sorteio com semente fixa, para a estimativa ser a mesma em toda execução.
 */
class PrefixNetworksTest {

  private final MutableClock clock =
      new MutableClock(Instant.parse("2026-12-25T10:00:00Z"), ZoneOffset.UTC);
  private final PrefixNetworks networks = new PrefixNetworks(new ClockTimeMeter(clock));
  private final Random random = new Random(20_261_225);
  private final List<Integer> reached = new ArrayList<>();

  @ParameterizedTest
  @ValueSource(ints = {1, 4, 16, 64, 256, 1_024, 2_048})
  void eachLevelIsReachedNearItsNumberOfNetworks(int level) {
    byte[] block = digest();
    int seen = 0;
    while (!reached.contains(level) && seen < level * 2 + 1) {
      networks.seen(block, digest(), reached::add);
      seen++;
    }

    // Três vezes o erro típico da estimativa, que é de 8% no nível mais alto.
    assertThat(seen).isBetween((int) (level * 0.75), (int) Math.ceil(level * 1.25));
    assertThat(reached).doesNotHaveDuplicates().isSorted().endsWith(level);
  }

  @Test
  void theSameNetworkCountsOnceAndEachBlockHasItsOwnCount() {
    byte[] block = digest();
    byte[] network = digest();
    for (int i = 0; i < 100; i++) {
      networks.seen(block, network, reached::add);
    }
    assertThat(reached).containsExactly(1);

    networks.seen(digest(), network, reached::add);
    assertThat(reached).containsExactly(1, 1);
  }

  @Test
  void aMinuteLaterTheCountStartsAgain() {
    byte[] block = digest();
    byte[] network = digest();
    networks.seen(block, network, reached::add);
    clock.advance(Duration.ofMinutes(1).minusNanos(1));
    networks.seen(block, network, reached::add);
    assertThat(reached).containsExactly(1);

    clock.advance(Duration.ofNanos(1));
    networks.seen(block, network, reached::add);
    assertThat(reached).containsExactly(1, 1);
  }

  @Test
  void theBlocksOfAMinuteStopAtTheCeilingAndTheKnownOnesGoOn() {
    byte[] known = digest();
    networks.seen(known, digest(), reached::add);
    for (int i = 0; i < 5_000; i++) {
      networks.seen(digest(), digest(), reached::add);
    }
    assertThat(networks.size()).isEqualTo(1_000);
    assertThat(reached).hasSize(1_000);

    for (int i = 0; i < 10; i++) {
      networks.seen(known, digest(), reached::add);
    }
    assertThat(reached).hasSize(1_001).endsWith(4);

    clock.advance(Duration.ofMinutes(1));
    networks.seen(digest(), digest(), reached::add);
    assertThat(networks.size()).isEqualTo(1);
  }

  private byte[] digest() {
    byte[] bytes = new byte[32];
    random.nextBytes(bytes);
    return bytes;
  }
}
