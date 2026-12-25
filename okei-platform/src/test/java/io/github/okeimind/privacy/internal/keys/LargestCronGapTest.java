package io.github.okeimind.privacy.internal.keys;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** O maior intervalo entre dois disparos, com o teto de 1 dia do verificador de destruição. */
class LargestCronGapTest {

  private static final Instant FROM = Instant.parse("2026-12-24T10:07:03.500Z");
  private static final Duration DAY = Duration.ofDays(1);

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "0 30 3 * * *     | PT24H",
        "0 0 */2 * * *    | PT2H",
        "0 */15 * * * *   | PT15M",
        "0 0 0,3,12 * * * | PT12H",
        "0 0 0,20 * * *   | PT20H",
        "* * * * * *      | PT1M",
        // Fora do modo local estas não sobem; no local, vale o teto
        "0 0 0 * * MON    | PT24H",
        "0 0 0 1 1 *      | PT24H",
        "0 0 0 30 2 *     | PT24H",
        "-                | PT24H",
        "not a cron       | PT24H"
      })
  void theLargestGapIsFoundAndNeverPassesTheCeiling(String cron, Duration expected) {
    assertThat(LargestCronGap.of(cron, FROM, DAY)).isEqualTo(expected);
  }
}
