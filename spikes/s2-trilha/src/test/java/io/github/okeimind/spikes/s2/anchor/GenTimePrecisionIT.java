package io.github.okeimind.spikes.s2.anchor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.groups.Tuple.tuple;

import io.github.okeimind.spikes.s2.AnchorPki;
import io.github.okeimind.spikes.s2.DatabaseAttacker.Times;
import io.github.okeimind.spikes.s2.SimulatedClock;
import io.github.okeimind.spikes.s2.verify.Issue.Kind;
import io.github.okeimind.spikes.s2.verify.VerificationReport;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Relógio com fração de segundo, como o relógio real. O {@code created_at} guarda microssegundos, e
 * a TSA de teste devolve o {@code genTime} truncado no segundo: o {@code genTime} sai antes do
 * {@code created_at}. A tolerância vale para os dois lados.
 */
class GenTimePrecisionIT {

  private static final Instant START = Instant.parse("2026-12-11T10:00:00.500Z");

  private static SimulatedClock clock;
  private static AnchorPki tsa;

  private AnchorFixture f;
  private String scope;

  @BeforeAll
  static void startTsa() throws Exception {
    clock = new SimulatedClock(START);
    tsa = AnchorPki.start(clock);
  }

  @AfterAll
  static void stopTsa() {
    tsa.close();
  }

  @BeforeEach
  void setUp() throws Exception {
    clock.set(START);
    f = new AnchorFixture(clock, tsa);
    scope = f.newScopeWithEvents(2);
  }

  @Test
  void intactChainTakenAtAFractionOfASecondPassesInBothModes() throws Exception {
    Checkpoint first = f.checkpoint().orElseThrow();
    f.append(scope, 2);
    f.checkpoint().orElseThrow();
    clock.advance(Checkpointer.HEARTBEAT);
    assertThat(f.checkpoint().orElseThrow().leafCount()).isZero();

    // O genTime sai truncado no segundo, antes do created_at
    assertThat(first.createdAt().getNano()).isEqualTo(500_000_000);
    assertThat(first.tsaGenTime()).isEqualTo(first.createdAt().truncatedTo(ChronoUnit.SECONDS));
    assertThat(first.tsaGenTime()).isBefore(first.createdAt());

    VerificationReport full = f.verifyFull(scope);
    assertThat(full.checkpointIssues()).isEmpty();
    assertThat(full.passed()).isTrue();
    VerificationReport databaseOnly = f.verify(f.verifier, scope);
    assertThat(databaseOnly.checkpointIssues()).isEmpty();
    assertThat(databaseOnly.passed()).isTrue();
  }

  @Test
  void genTimeMoreThanTheToleranceBeforeTheCheckpointTimeFails() throws Exception {
    f.checkpoint().orElseThrow();
    Instant now = clock.instant();
    // Cabeçalho com instante 6 minutos depois do carimbo novo
    f.attacker.forgeCheckpoints(
        1,
        1,
        tsa.stamper(),
        clock,
        c -> new Times(c.createdAt().plus(Duration.ofMinutes(6)), c.createdAt()));
    clock.set(now.plus(Duration.ofMinutes(10)));

    VerificationReport report = f.verify(f.verifier, scope);
    assertThat(report.passed()).isFalse();
    assertThat(report.checkpointIssues())
        .extracting(i -> tuple(i.kind(), i.checkpointId()))
        .containsExactly(tuple(Kind.STAMP_TIME_MISMATCH, 1L));
  }
}
