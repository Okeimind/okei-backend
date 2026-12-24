package io.github.okeimind.audit.verify;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.audit.AuditScope;
import io.github.okeimind.audit.verify.TrailSource.Checkpoint;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

/**
 * Regras de tempo da âncora: janela absoluta do {@code genTime}, ordem, lacuna, evento retroativo,
 * leitura do carimbo e os parâmetros (tolerância, limite da lacuna, resolução do {@code genTime} e
 * diferença de relógio).
 */
class GenTimeRulesTest {

  private static final String ENV = "production";
  private static final Instant CREATED = Instant.parse("2026-12-19T10:00:00.500Z");

  private final GenTimeRules rules = new GenTimeRules(VerifierOptions.defaults());

  @ParameterizedTest(name = "genTime {0}: {1}")
  @CsvSource({
    "2026-12-19T10:00:00Z, true",
    "2026-12-19T10:00:00.500Z, true",
    "2026-12-19T10:05:00.500Z, true",
    "2026-12-19T09:55:00.500Z, true",
    "2026-12-19T10:05:00.501Z, false",
    "2026-12-19T09:55:00.499Z, false",
    "2026-12-19T10:06:00.500Z, false",
    "2026-12-19T09:54:00Z, false",
  })
  void windowIsTheAbsoluteDistanceInBothDirections(String genTime, boolean inside) {
    assertThat(rules.withinWindow(CREATED, Instant.parse(genTime))).isEqualTo(inside);
  }

  /**
   * O minuto de tolerância dos controles periódicos não vale aqui. Um carimbo 30 s à frente segue o
   * {@code max-stamp-delay}, para os dois lados: com 20 s de limite ele fica fora, e com o padrão
   * um de 2 min fica dentro.
   */
  @Test
  void aStampAheadFollowsTheVerifierLimitAndNotTheToleranceOfTheControls() {
    GenTimeRules strict =
        new GenTimeRules(VerifierOptions.defaults().withMaxStampDelay(Duration.ofSeconds(20)));
    assertThat(strict.withinWindow(CREATED, CREATED.plusSeconds(30))).isFalse();
    assertThat(strict.withinWindow(CREATED, CREATED.plusSeconds(20))).isTrue();
    assertThat(rules.withinWindow(CREATED, CREATED.plusSeconds(120))).isTrue();
  }

  @Test
  void genTimeGoingBackIsOutOfOrderAndEqualIsNot() {
    Instant first = Instant.parse("2026-12-19T10:00:00Z");
    assertThat(rules.outOfOrder(first, first.minusSeconds(1))).isTrue();
    assertThat(rules.outOfOrder(first, first)).isFalse();
    assertThat(rules.outOfOrder(first, first.plusSeconds(1))).isFalse();
  }

  @Test
  void intervalAboveTheGapLimitIsAGap() {
    Instant first = Instant.parse("2026-12-19T10:00:00Z");
    assertThat(rules.gap(first, first.plus(Duration.ofMinutes(75)))).isEmpty();
    assertThat(rules.gap(first, first.plus(Duration.ofHours(1)))).isEmpty();
    assertThat(rules.gap(first, first.plus(Duration.ofMinutes(75)).plusMillis(1)))
        .hasValue(Duration.ofMinutes(75).plusMillis(1));
  }

  @Test
  void eventMoreThanTheGapLimitBeforeTheStampIsRetroactive() {
    Instant genTime = Instant.parse("2026-12-19T12:00:00Z");
    assertThat(rules.retroactive(genTime.minus(Duration.ofMinutes(75)), genTime)).isFalse();
    assertThat(rules.retroactive(genTime.minus(Duration.ofMinutes(76)), genTime)).isTrue();
  }

  // Parâmetros

  @Test
  void toleranceSmallerThanTheResolutionPlusTheClockSkewIsRefused() {
    VerifierOptions defaults = VerifierOptions.defaults();
    assertThatThrownBy(() ->
            new VerifierOptions(
                Duration.ofSeconds(1),
                defaults.gapLimit(),
                Duration.ofSeconds(1),
                Duration.ofMillis(500),
                defaults.pageSize(),
                defaults.timeLimit(),
                defaults.queryTimeout(),
                defaults.maxListedFindings()))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("genTimeResolution plus clockSkew");
    assertThat(
            new VerifierOptions(
                    Duration.ofMillis(1500),
                    defaults.gapLimit(),
                    Duration.ofSeconds(1),
                    Duration.ofMillis(500),
                    defaults.pageSize(),
                    defaults.timeLimit(),
                    defaults.queryTimeout(),
                    defaults.maxListedFindings())
                .maxStampDelay())
        .isEqualTo(Duration.ofMillis(1500));
  }

  @Test
  void parametersAreReadFromTheOkeiAuditVerifyProperties() {
    StandardEnvironment environment = new StandardEnvironment();
    environment
        .getPropertySources()
        .addFirst(
            new MapPropertySource(
                "test",
                Map.of(
                    "okei.audit.verify.max-stamp-delay", "3m",
                    "okei.audit.verify.gap-limit", "90m",
                    "okei.audit.verify.gen-time-resolution", "1ms",
                    "okei.audit.verify.clock-skew", "2s",
                    "okei.audit.verify.page-size", "200")));

    VerifierOptions options = VerifierOptions.from(environment);

    assertThat(options.maxStampDelay()).isEqualTo(Duration.ofMinutes(3));
    assertThat(options.gapLimit()).isEqualTo(Duration.ofMinutes(90));
    assertThat(options.genTimeResolution()).isEqualTo(Duration.ofMillis(1));
    assertThat(options.clockSkew()).isEqualTo(Duration.ofSeconds(2));
    assertThat(options.pageSize()).isEqualTo(200);
    assertThat(VerifierOptions.from(new StandardEnvironment()))
        .isEqualTo(VerifierOptions.defaults());
  }

  // Carimbo lido do token

  private static MemoryAnchor anchored() {
    MemoryAnchor anchor = new MemoryAnchor();
    AuditScope scope = AuditScope.envelope(UUID.randomUUID());
    anchor.appendMany(ENV, scope, 2);
    anchor.checkpoint(ENV);
    anchor.clock.advance(Duration.ofHours(1));
    anchor.appendMany(ENV, scope, 1);
    anchor.checkpoint(ENV);
    assertThat(anchor.verify(ENV).passed()).as("controle").isTrue();
    return anchor;
  }

  private static List<Reason> reasonsOf(VerificationReport report, long id) {
    return report.checkpointFindings().stream()
        .filter(f -> f.checkpointId() == id)
        .flatMap(f -> f.reasons().stream())
        .toList();
  }

  private static Checkpoint withToken(Checkpoint row, byte[] token, Instant genTimeColumn) {
    return new Checkpoint(
        row.id(),
        row.createdAt(),
        row.leafCount(),
        row.merkleRoot(),
        row.prevCheckpointHash(),
        row.checkpointHash(),
        token,
        genTimeColumn);
  }

  @Test
  void bytesThatAreNotAStampFail() {
    MemoryAnchor anchor = anchored();
    Checkpoint second = anchor.trail.checkpoints(ENV).get(2L);
    anchor.replace(
        ENV,
        withToken(second, "nao e carimbo".getBytes(StandardCharsets.UTF_8), second.tsaGenTime()));

    assertThat(reasonsOf(anchor.verify(ENV), 2)).containsExactly(Reason.STAMP_INVALID);
  }

  @Test
  void stampOfAnotherCheckpointHashFails() {
    MemoryAnchor anchor = anchored();
    Checkpoint second = anchor.trail.checkpoints(ENV).get(2L);
    byte[] other = anchor.stamps.stamp("ab".repeat(32), second.createdAt());
    anchor.replace(ENV, withToken(second, other, TestStamps.genTimeOf(other)));

    assertThat(reasonsOf(anchor.verify(ENV), 2)).containsExactly(Reason.STAMP_DIGEST_MISMATCH);
  }

  @Test
  void genTimeColumnDifferentFromTheTokenFails() {
    MemoryAnchor anchor = anchored();
    Checkpoint second = anchor.trail.checkpoints(ENV).get(2L);
    anchor.replace(ENV, withToken(second, second.tsaToken(), second.tsaGenTime().plusSeconds(1)));

    assertThat(reasonsOf(anchor.verify(ENV), 2)).containsExactly(Reason.STAMP_TIME_MISMATCH);
  }

  /**
   * Tolerância de 3 minutos com o carimbo 4 minutos depois reprova; a padrão passa. A tolerância
   * vem da opção, e não de um valor fixo.
   */
  @Test
  void toleranceIsReadFromTheOptions() {
    MemoryAnchor anchor = new MemoryAnchor();
    anchor.tsaOffset = Duration.ofMinutes(4);
    AuditScope scope = AuditScope.envelope(UUID.randomUUID());
    anchor.appendMany(ENV, scope, 1);
    anchor.checkpoint(ENV);

    assertThat(anchor.verify(ENV).passed()).isTrue();
    VerificationReport strict =
        anchor
            .verifier(VerifierOptions.defaults().withMaxStampDelay(Duration.ofMinutes(3)))
            .verify(ENV, ScopeSelection.all());
    assertThat(reasonsOf(strict, 1)).containsExactly(Reason.STAMP_TIME_MISMATCH);
  }

  @Test
  void stampMoreThanTheToleranceBeforeOrAfterTheCheckpointFails() {
    for (Duration offset : List.of(Duration.ofMinutes(6), Duration.ofMinutes(-6))) {
      MemoryAnchor anchor = new MemoryAnchor();
      anchor.tsaOffset = offset;
      anchor.appendMany(ENV, AuditScope.envelope(UUID.randomUUID()), 1);
      anchor.checkpoint(ENV);

      assertThat(reasonsOf(anchor.verify(ENV), 1))
          .as("offset %s", offset)
          .containsExactly(Reason.STAMP_TIME_MISMATCH);
    }
  }

  @Test
  void genTimeBeforeThePreviousFailsOutOfOrder() {
    MemoryAnchor anchor = anchored();
    // Instante e carimbo 30 minutos antes do genTime do anterior
    anchor.clock.advance(Duration.ofMinutes(-30));
    anchor.checkpoint(ENV);

    assertThat(reasonsOf(anchor.verify(ENV), 3)).containsExactly(Reason.GEN_TIME_OUT_OF_ORDER);
  }

  @Test
  void intervalAboveTheGapLimitIsReportedWithBothIdsAndDoesNotFail() {
    MemoryAnchor anchor = anchored();
    anchor.clock.advance(Duration.ofHours(2));
    anchor.checkpoint(ENV);

    VerificationReport report = anchor.verify(ENV);

    assertThat(report.passed()).isTrue();
    assertThat(report.gaps()).containsExactly(new AnchorGap(2, 3, Duration.ofHours(2)));
    assertThat(report.totals().gaps()).isEqualTo(1);
  }

  // Evento retroativo

  private static VerificationReport retroactiveCase(
      Duration eventBeforeFirstCheckpoint, Duration secondCheckpointAfterFirst) {
    MemoryAnchor anchor = new MemoryAnchor();
    AuditScope other = AuditScope.envelope(UUID.randomUUID());
    anchor.appendMany(ENV, other, 1);
    anchor.checkpoint(ENV);
    Instant first = anchor.clock.instant();
    anchor.clock.set(first.minus(eventBeforeFirstCheckpoint));
    anchor.appendMany(ENV, AuditScope.envelope(UUID.randomUUID()), 1);
    anchor.clock.set(first.plus(secondCheckpointAfterFirst));
    anchor.checkpoint(ENV);
    return anchor.verify(ENV);
  }

  @Test
  void eventDatedLongBeforeItsFirstCheckpointIsARetroactiveSignal() {
    VerificationReport report = retroactiveCase(Duration.ofHours(2), Duration.ofMinutes(59));

    assertThat(report.passed()).isTrue();
    assertThat(report.retroactiveEvents())
        .singleElement()
        .satisfies(event -> {
          assertThat(event.seq()).isEqualTo(1);
          assertThat(event.checkpointId()).isEqualTo(2);
          assertThat(event.lead()).isEqualTo(Duration.ofMinutes(179));
        });
  }

  @Test
  void eventDatedInsideAGapIsNotASignal() {
    VerificationReport report = retroactiveCase(Duration.ofMinutes(-10), Duration.ofHours(3));

    assertThat(report.gaps()).hasSize(1);
    assertThat(report.retroactiveEvents()).isEmpty();
  }

  @Test
  void eventDatedInsideTheIntervalIsNotASignal() {
    VerificationReport report = retroactiveCase(Duration.ofMinutes(-30), Duration.ofMinutes(59));

    assertThat(report.retroactiveEvents()).isEmpty();
    assertThat(report.totals().retroactiveEvents()).isZero();
  }
}
