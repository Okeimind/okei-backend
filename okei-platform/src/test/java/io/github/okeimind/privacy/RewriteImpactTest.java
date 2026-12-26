package io.github.okeimind.privacy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import io.github.okeimind.privacy.RewriteImpact.SignerWait;
import io.github.okeimind.privacy.RewriteImpact.Verdict;
import io.github.okeimind.privacy.RewriteImpact.Window;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;

/** Os três limites do que o cliente percebe na reescrita, que a medição relata por rodada. */
class RewriteImpactTest {

  private static final Duration LOCK_TIMEOUT = Duration.ofSeconds(1);
  private static final Duration BETWEEN_ROUNDS = Duration.ofHours(23);

  @Test
  void roundWithoutRefusalFitsTheThreeLimits() {
    RewriteImpact impact = impact(List.of(), List.of(), rewrites(0.9));

    assertThat(impact.windows()).hasSize(16).allMatch(window -> window.ceiling() == 0);
    assertThat(impact.window()).isEqualTo(Verdict.WITHIN);
    assertThat(impact.signer()).isEqualTo(Verdict.WITHIN);
    assertThat(impact.daily(BETWEEN_ROUNDS)).isEqualTo(Verdict.WITHIN);
    assertThat(impact.overall(BETWEEN_ROUNDS)).isEqualTo(Verdict.WITHIN);
  }

  @Test
  void windowAboveTwoSecondsIsPerceptible() {
    Map<Integer, Double> rewrites = rewrites(1);
    rewrites.put(3, 3.5);

    RewriteImpact impact = impact(refusals(3, 10, 12.1), List.of(), rewrites);

    assertThat(impact.windows().get(3).observed()).isCloseTo(2.1, within(1e-6));
    assertThat(impact.windows().get(3).ceiling()).isCloseTo(2.5, within(1e-6));
    assertThat(impact.window()).isEqualTo(Verdict.PERCEPTIBLE);
    assertThat(impact.overall(BETWEEN_ROUNDS)).isEqualTo(Verdict.PERCEPTIBLE);
  }

  /** No limite exato cabe: perceptível é passar dele. */
  @Test
  void windowOfTwoSecondsFits() {
    Map<Integer, Double> rewrites = rewrites(1);
    rewrites.put(3, 3.0);

    RewriteImpact impact = impact(refusals(3, 10, 12), List.of(), rewrites);

    assertThat(impact.windows().get(3)).isEqualTo(new Window(3, 2, 2));
    assertThat(impact.window()).isEqualTo(Verdict.WITHIN);
    assertThat(impact.signer()).isEqualTo(Verdict.WITHIN);
  }

  /** As leituras são poucas por partição: a janela real pode passar do que elas mostram. */
  @Test
  void rewriteLongerThanWhatTheReadsShowIsUndecided() {
    Map<Integer, Double> rewrites = rewrites(1);
    rewrites.put(3, 3.1);

    RewriteImpact impact = impact(refusals(3, 10, 11.9), List.of(), rewrites);

    assertThat(impact.window()).isEqualTo(Verdict.UNDECIDED);
    assertThat(impact.signer()).isEqualTo(Verdict.UNDECIDED);
    assertThat(impact.daily(BETWEEN_ROUNDS)).isEqualTo(Verdict.WITHIN);
    assertThat(impact.overall(BETWEEN_ROUNDS)).isEqualTo(Verdict.UNDECIDED);
  }

  @Test
  void partitionWithoutARewriteTimeIsUndecided() {
    Map<Integer, Double> rewrites = rewrites(1);
    rewrites.remove(7);

    assertThat(impact(List.of(), List.of(), rewrites).window()).isEqualTo(Verdict.UNDECIDED);
  }

  /** A leitura sem conexão também é 503, e o tempo dela não está em janela nenhuma. */
  @Test
  void readWithoutAConnectionLeavesTheWindowUndecided() {
    KeyRequest read = new KeyRequest(3, 0, 0, KeyRequest.NO_CONNECTION);

    RewriteImpact impact = impact(List.of(read), List.of(), rewrites(1));

    assertThat(impact.withoutConnection()).isEqualTo(1);
    assertThat(impact.window()).isEqualTo(Verdict.UNDECIDED);
    assertThat(impact.daily(BETWEEN_ROUNDS)).isEqualTo(Verdict.WITHIN);
    assertThat(impact.overall(BETWEEN_ROUNDS)).isEqualTo(Verdict.UNDECIDED);
    assertThat(impact.lines(BETWEEN_ROUNDS))
        .anyMatch(line -> line.contains("com 1 leituras sem conexão fora dela: a medida não"));
  }

  @Test
  void readWithoutAConnectionDoesNotHideAPerceptibleWindow() {
    List<KeyRequest> reads = new ArrayList<>(refusals(3, 10, 12.1));
    reads.add(new KeyRequest(5, 0, 0, KeyRequest.NO_CONNECTION));

    assertThat(impact(reads, List.of(), rewrites(3)).window()).isEqualTo(Verdict.PERCEPTIBLE);
  }

  @Test
  void secondRefusalInARowIsPerceptible() {
    SignerWait once = new SignerWait(3, 0, List.of(KeyRequest.LOCK_TIMEOUT));
    SignerWait twice =
        new SignerWait(3, 0, List.of(KeyRequest.LOCK_TIMEOUT, KeyRequest.LOCK_TIMEOUT));

    assertThat(impact(List.of(), List.of(once), rewrites(1)).signer()).isEqualTo(Verdict.WITHIN);
    RewriteImpact refusedTwice = impact(List.of(), List.of(once, twice), rewrites(1));
    assertThat(refusedTwice.signer()).isEqualTo(Verdict.PERCEPTIBLE);
    assertThat(refusedTwice.refusedTwice()).isEqualTo(1);
    assertThat(refusedTwice.longestRefusal()).isEqualTo(2);
    assertThat(refusedTwice.overall(BETWEEN_ROUNDS)).isEqualTo(Verdict.PERCEPTIBLE);
  }

  /** 0,1% de uma rodada a cada 23 h são 82,8 s de recusa, somadas as partições. */
  @Test
  void shareOfTheDayAddsTheWindowsOfAllPartitions() {
    List<KeyRequest> reads = new ArrayList<>();
    for (int partition = 0; partition < 16; partition++) {
      reads.addAll(refusals(partition, 0, 5.17));
    }

    RewriteImpact below = impact(reads, List.of(), rewrites(6.17));
    assertThat(below.dailyPercent(BETWEEN_ROUNDS)).isCloseTo(0.0999, within(1e-4));
    assertThat(below.daily(BETWEEN_ROUNDS)).isEqualTo(Verdict.WITHIN);

    assertThat(impact(reads, List.of(), rewrites(6.2)).daily(BETWEEN_ROUNDS))
        .isEqualTo(Verdict.UNDECIDED);

    reads.addAll(refusals(0, 0, 5.3));
    RewriteImpact above = impact(reads, List.of(), rewrites(6.17));
    assertThat(above.daily(BETWEEN_ROUNDS)).isEqualTo(Verdict.PERCEPTIBLE);
    assertThat(above.dailyPercent(BETWEEN_ROUNDS)).isCloseTo(0.10006, within(1e-4));
  }

  /** 86,4 s por dia, com 32 s de recusa por rodada: cabem 2,7, e 1,04 já é a rodada do dia. */
  @Test
  void rewritesRedoneInTheDayAreCountedAgainstWhatIsLeftOfTheLimit() {
    assertThat(impact(List.of(), List.of(), rewrites(3)).extraRewritesInADay(BETWEEN_ROUNDS))
        .hasValue(1);
    assertThat(impact(List.of(), List.of(), rewrites(9)).extraRewritesInADay(BETWEEN_ROUNDS))
        .hasValue(0);
    assertThat(impact(List.of(), List.of(), rewrites(1)).extraRewritesInADay(BETWEEN_ROUNDS))
        .isEmpty();
  }

  @Test
  void reportHasEachPartitionTheThreeLimitsAndTheVerdict() {
    assertThat(impact(List.of(), List.of(), rewrites(1)).lines(BETWEEN_ROUNDS))
        .hasSize(22)
        .contains("  para o cliente: cabe");
  }

  private static RewriteImpact impact(
      List<KeyRequest> reads, List<SignerWait> signers, Map<Integer, Double> rewrites) {
    return RewriteImpact.of(reads, signers, rewrites, LOCK_TIMEOUT);
  }

  private static Map<Integer, Double> rewrites(double seconds) {
    Map<Integer, Double> rewrites = new TreeMap<>();
    for (int partition = 0; partition < 16; partition++) {
      rewrites.put(partition, seconds);
    }
    return rewrites;
  }

  private static List<KeyRequest> refusals(int partition, double first, double last) {
    return List.of(refusal(partition, first), refusal(partition, last));
  }

  private static KeyRequest refusal(int partition, double second) {
    return new KeyRequest(partition, (long) (second * 1e9), 0, KeyRequest.LOCK_TIMEOUT);
  }
}
