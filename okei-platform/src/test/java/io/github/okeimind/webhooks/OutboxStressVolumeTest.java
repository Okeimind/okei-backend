package io.github.okeimind.webhooks;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Decisão do volume do estresse do outbox, com o ambiente passado por parâmetro. */
class OutboxStressVolumeTest {

  private static final Map<String, String> LOCAL = Map.of();
  private static final Map<String, String> MAIN_CI = github("push", "refs/heads/main");

  private static Map<String, String> github(String event, String ref) {
    return Map.of("GITHUB_ACTIONS", "true", "GITHUB_EVENT_NAME", event, "GITHUB_REF", ref);
  }

  @Test
  void withoutThePropertyTheVolumeIsTheCommonOne() {
    assertThat(OutboxStressVolume.committedPerRound(null, LOCAL)).isEqualTo(5_000);
  }

  @ParameterizedTest
  @ValueSource(ints = {300, 200_000})
  void outsideTheMainCiThePropertyRulesAboveAndBelowTheCommonVolume(int committed) {
    assertThat(OutboxStressVolume.committedPerRound(String.valueOf(committed), LOCAL))
        .isEqualTo(committed);
  }

  @ParameterizedTest
  @CsvSource({
    "pull_request, refs/pull/7/merge",
    "pull_request, refs/heads/main",
    "push, refs/heads/other"
  })
  void anyOtherCiRunStaysOnTheCommonVolume(String event, String ref) {
    assertThat(OutboxStressVolume.committedPerRound(null, github(event, ref))).isEqualTo(5_000);
  }

  @ParameterizedTest
  @NullSource
  @ValueSource(strings = {"5000", "199999"})
  void theMainCiRefusesLessThanTheFullVolumeAndNamesTheProperty(String property) {
    assertThatThrownBy(() -> OutboxStressVolume.committedPerRound(property, MAIN_CI))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("-Dokei.outbox.stress.committed=200000");
  }

  @ParameterizedTest
  @ValueSource(ints = {200_000, 300_000})
  void theMainCiRunsWithTheFullVolumeOrMore(int committed) {
    assertThat(OutboxStressVolume.committedPerRound(String.valueOf(committed), MAIN_CI))
        .isEqualTo(committed);
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "0", "-1", "200_000", "3000000000"})
  void aValueThatIsNotAPositiveIntegerIsRefusedInsteadOfIgnored(String property) {
    assertThatThrownBy(() -> OutboxStressVolume.committedPerRound(property, LOCAL))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("okei.outbox.stress.committed");
  }
}
