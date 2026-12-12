package io.github.okeimind.spikes.s2.anchor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.groups.Tuple.tuple;

import io.github.okeimind.spikes.s2.AnchorPki;
import io.github.okeimind.spikes.s2.DatabaseAttacker.Times;
import io.github.okeimind.spikes.s2.SimulatedClock;
import io.github.okeimind.spikes.s2.verify.Gap;
import io.github.okeimind.spikes.s2.verify.Issue.Kind;
import io.github.okeimind.spikes.s2.verify.TrailVerifier;
import io.github.okeimind.spikes.s2.verify.VerificationReport;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Sinal do {@code genTime} no modo só com o banco, com batimento de hora em hora pelo relógio
 * simulado: fora de ordem reprova; a lacuna entra no relatório sem reprovar.
 */
class GenTimeSignalIT {

  private static final Instant START = Instant.parse("2026-12-11T06:00:00Z");

  private static SimulatedClock clock;
  private static AnchorPki tsa;

  private AnchorFixture f;
  private String scope;
  private List<Checkpoint> intact;

  @BeforeAll
  static void startTsa() throws Exception {
    clock = new SimulatedClock(START);
    tsa = AnchorPki.start(clock);
  }

  @AfterAll
  static void stopTsa() {
    tsa.close();
  }

  /**
   * Cinco checkpoints com 1 h entre um e outro: 1 com eventos, 2 de batimento, 3 com um evento
   * novo, 4 e 5 de batimento.
   */
  @BeforeEach
  void setUp() throws Exception {
    clock.set(START);
    f = new AnchorFixture(clock, tsa);
    scope = f.newScopeWithEvents(2);
    f.checkpoint().orElseThrow();
    Duration untilDue = Checkpointer.HEARTBEAT.minusSeconds(30);
    clock.advance(untilDue);
    assertThat(f.checkpoint().orElseThrow().leafCount()).isZero();
    clock.advance(untilDue.minusSeconds(1));
    f.append(scope, 1);
    assertThat(f.checkpoint().orElseThrow().leafCount()).isEqualTo(1);
    for (int i = 0; i < 2; i++) {
      clock.advance(untilDue);
      assertThat(f.checkpoint().orElseThrow().leafCount()).isZero();
    }
    intact = f.checkpoints();
    assertThat(intact).hasSize(5);
  }

  @Test
  void intactChainWithHeartbeatHasNoGap() throws Exception {
    for (int i = 1; i < intact.size(); i++) {
      assertThat(Duration.between(intact.get(i - 1).tsaGenTime(), intact.get(i).tsaGenTime()))
          .isEqualTo(Checkpointer.HEARTBEAT);
    }
    VerificationReport report = f.verify(f.verifier, scope);
    assertThat(report.passed()).isTrue();
    assertThat(report.gaps()).isEmpty();
    assertThat(f.verifyFull(scope).gaps()).isEmpty();
  }

  @Test
  void genTimeOutOfOrderFails() throws Exception {
    Instant now = clock.instant();
    // O último é refeito com instante e carimbo anteriores ao genTime do 4
    Instant earlier = intact.get(3).tsaGenTime().minus(Duration.ofMinutes(10));
    f.attacker.forgeCheckpoints(5, 5, tsa.stamper(), clock, c -> new Times(earlier, earlier));
    clock.set(now);

    VerificationReport report = f.verify(f.verifier, scope);
    assertThat(report.passed()).isFalse();
    assertThat(report.checkpointIssues())
        .extracting(i -> tuple(i.kind(), i.checkpointId()))
        .containsExactly(tuple(Kind.GEN_TIME_OUT_OF_ORDER, 5L));
    assertThat(report.gaps()).isEmpty();
  }

  @Test
  void middleCheckpointReplacedAndRestampedToTheEndShowsAGapWithoutFailing() throws Exception {
    // Trocar o 3 obriga a carimbar de novo do 3 ao 5, todos depois da troca
    Instant change = clock.instant().plus(Duration.ofMinutes(10));
    f.alterEventConsistently(scope, 3);
    f.attacker.forgeCheckpoints(
        3,
        5,
        tsa.stamper(),
        clock,
        c -> {
          Instant at = change.plusSeconds(c.id() - 3);
          return new Times(at, at);
        });
    clock.set(change.plus(Duration.ofMinutes(1)));

    VerificationReport report = f.verify(f.verifier, scope);
    assertThat(report.passed()).isTrue();
    Duration expected = Duration.between(intact.get(1).tsaGenTime(), change);
    assertThat(expected).isGreaterThan(Duration.ofMinutes(75));
    assertThat(report.gaps()).containsExactly(new Gap(2, 3, expected));
    assertThat(Gap.CODE).isEqualTo("anchor_gap");

    // A verificação completa reprova a troca
    assertThat(f.verifyFull(scope).passed()).isFalse();
  }

  @Test
  void stampToleranceIsConfigurable() throws Exception {
    // Carimbo novo 4 minutos depois do instante do checkpoint 5
    f.alterEventConsistently(scope, 3);
    Instant now = clock.instant();
    f.attacker.forgeCheckpoints(
        3, 5, tsa.stamper(), clock, c -> new Times(c.createdAt(), c.createdAt().plusSeconds(240)));
    clock.set(now.plus(Duration.ofMinutes(5)));

    assertThat(f.verify(f.verifier, scope).passed()).isTrue();
    TrailVerifier strict =
        new TrailVerifier(
            tsa.validator(clock),
            TrailVerifier.Options.defaults().withMaxStampDelay(Duration.ofMinutes(3)));
    VerificationReport report = f.verify(strict, scope);
    assertThat(report.passed()).isFalse();
    assertThat(report.checkpointIssues())
        .extracting(i -> tuple(i.kind(), i.checkpointId()))
        .containsExactly(
            tuple(Kind.STAMP_TIME_MISMATCH, 3L),
            tuple(Kind.STAMP_TIME_MISMATCH, 4L),
            tuple(Kind.STAMP_TIME_MISMATCH, 5L));
  }
}
