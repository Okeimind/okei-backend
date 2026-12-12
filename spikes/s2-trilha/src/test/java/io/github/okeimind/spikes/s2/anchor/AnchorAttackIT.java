package io.github.okeimind.spikes.s2.anchor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.groups.Tuple.tuple;

import io.github.okeimind.spikes.s2.AnchorPki;
import io.github.okeimind.spikes.s2.DatabaseAttacker.Times;
import io.github.okeimind.spikes.s2.SimulatedClock;
import io.github.okeimind.spikes.s2.anchor.Checkpointer.Divergence;
import io.github.okeimind.spikes.s2.anchor.Checkpointer.Outcome;
import io.github.okeimind.spikes.s2.verify.EventStatus;
import io.github.okeimind.spikes.s2.verify.Gap;
import io.github.okeimind.spikes.s2.verify.Issue.Kind;
import io.github.okeimind.spikes.s2.verify.VerificationReport;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import java.util.stream.LongStream;
import org.assertj.core.groups.Tuple;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Ataques à âncora de quem tem escrita no banco e acesso à mesma TSA, sem acesso de remoção à WORM.
 * Cada ataque parte de uma cadeia ancorada e intacta, que passa na verificação completa; depois do
 * ataque, a verificação completa reprova e o modo só com o banco não reprova (controle negativo).
 */
class AnchorAttackIT {

  private static final Instant START = Instant.parse("2026-12-10T09:00:00Z");

  private static SimulatedClock clock;
  private static AnchorPki tsa;

  private AnchorFixture f;
  private String scope;
  private String untouched;

  @BeforeAll
  static void startTsa() throws Exception {
    clock = new SimulatedClock(START);
    tsa = AnchorPki.start(clock);
  }

  @AfterAll
  static void stopTsa() {
    tsa.close();
  }

  /** Três checkpoints com dois eventos novos do escopo cada; o evento 5 só o 3 cobre. */
  @BeforeEach
  void setUp() throws Exception {
    clock.set(START);
    f = new AnchorFixture(clock, tsa);
    scope = f.newScopeWithEvents(2);
    untouched = f.newScopeWithEvents(3);
    f.checkpoint().orElseThrow();
    for (int i = 0; i < 2; i++) {
      f.append(scope, 2);
      f.checkpoint().orElseThrow();
    }
    // Controle positivo: a cadeia intacta passa nos dois modos
    assertThat(f.verifyFull(scope, untouched).passed()).isTrue();
    assertThat(f.verify(f.verifier, scope, untouched).passed()).isTrue();
  }

  private static List<Tuple> issues(VerificationReport report) {
    return report.checkpointIssues().stream().map(i -> tuple(i.kind(), i.checkpointId())).toList();
  }

  private static List<Tuple> missingInDatabase(long fromId, long toId) {
    List<Tuple> expected = new ArrayList<>();
    LongStream.rangeClosed(fromId, toId)
        .forEach(id -> expected.add(tuple(Kind.CHECKPOINT_MISSING_IN_DATABASE, id)));
    return expected;
  }

  private void assertDatabaseOnlyModeDoesNotFail() throws Exception {
    VerificationReport databaseOnly = f.verify(f.verifier, scope, untouched);
    assertThat(databaseOnly.passed()).isTrue();
    assertThat(databaseOnly.checkpointIssues()).isEmpty();
  }

  // (a) Carimbo novo da mesma TSA

  enum Restamp {
    /** Três dias depois, com o instante do checkpoint trocado pelo genTime novo. */
    THREE_DAYS_LATER_WITH_THE_NEW_TIME(c ->
        new Times(c.createdAt().plus(Duration.ofDays(3)), c.createdAt().plus(Duration.ofDays(3)))),
    /** Quatro minutos depois, com o instante do checkpoint mantido, dentro da tolerância. */
    FOUR_MINUTES_LATER_WITH_THE_ORIGINAL_TIME(
        c -> new Times(c.createdAt(), c.createdAt().plus(Duration.ofMinutes(4))));

    final Function<Checkpoint, Times> plan;

    Restamp(Function<Checkpoint, Times> plan) {
      this.plan = plan;
    }
  }

  @ParameterizedTest
  @EnumSource(Restamp.class)
  void rewriteWithANewStampFromTheSameTsaFailsTheFullVerification(Restamp restamp)
      throws Exception {
    Instant now = clock.instant();
    f.alterEventConsistently(scope, 5);
    f.attacker.forgeCheckpoints(3, 3, tsa.stamper(), clock, restamp.plan);
    clock.set(now.plus(Duration.ofDays(3)).plus(Duration.ofMinutes(5)));

    VerificationReport full = f.verifyFull(scope, untouched);
    assertThat(full.passed()).isFalse();
    assertThat(issues(full)).containsExactly(tuple(Kind.CHECKPOINT_DIFFERS_FROM_WORM, 3L));
    assertThat(full.scope(scope).statusOf(5)).isEqualTo(EventStatus.FAILED);

    assertDatabaseOnlyModeDoesNotFail();
    // No modo só com o banco, a variante de três dias deixa uma lacuna como sinal; a de 4 minutos,
    // não
    List<Gap> gaps = f.verify(f.verifier, scope, untouched).gaps();
    if (restamp == Restamp.THREE_DAYS_LATER_WITH_THE_NEW_TIME) {
      assertThat(gaps)
          .extracting(Gap::fromCheckpointId, Gap::toCheckpointId)
          .containsExactly(tuple(2L, 3L));
    } else {
      assertThat(gaps).isEmpty();
    }
  }

  // (b) Último checkpoint apagado

  @Test
  void deletedLastCheckpointFailsTheFullVerification() throws Exception {
    f.alterEventConsistently(scope, 5);
    f.attacker.deleteCheckpoint(3);

    VerificationReport full = f.verifyFull(scope, untouched);
    assertThat(full.passed()).isFalse();
    assertThat(issues(full)).containsExactlyElementsOf(missingInDatabase(3, 3));

    assertDatabaseOnlyModeDoesNotFail();
    assertThat(f.verify(f.verifier, scope).scope(scope).statusOf(5))
        .isEqualTo(EventStatus.UNANCHORED);
  }

  // (c) Cauda apagada, evento alterado e o job rodado em seguida

  @ParameterizedTest
  @ValueSource(longs = {2, 1})
  void deletedTailReanchoredByTheJobFailsTheFullVerification(long fromId) throws Exception {
    f.attacker.deleteCheckpointsFrom(fromId);
    f.alterEventConsistently(scope, 5);

    // O job com a WORM não reancora: para com divergência
    Checkpointer.Run run = f.run();
    assertThat(run.outcome()).isEqualTo(Outcome.DIVERGENCE);
    assertThat(run.divergence()).isEqualTo(Divergence.CHECKPOINTS_MISSING_IN_DATABASE);
    VerificationReport afterJob = f.verifyFull(scope, untouched);
    assertThat(afterJob.passed()).isFalse();
    assertThat(issues(afterJob)).containsExactlyElementsOf(missingInDatabase(fromId, 3));
    assertDatabaseOnlyModeDoesNotFail();

    // O job sem a WORM, como o da parte 1, reancora a cadeia reescrita com carimbos legítimos
    Checkpointer.Run reanchor = f.run(Checkpointer.withoutWorm(tsa.stamper(), clock));
    assertThat(reanchor.outcome()).isEqualTo(Outcome.WRITTEN);
    assertThat(reanchor.written()).isNotNull();
    assertThat(reanchor.written().id()).isEqualTo(fromId);

    VerificationReport databaseOnly = f.verify(f.verifier, scope, untouched);
    assertThat(databaseOnly.passed()).isTrue();
    assertThat(databaseOnly.scope(scope).statusOf(6)).isEqualTo(EventStatus.VERIFIED);

    VerificationReport full = f.verifyFull(scope, untouched);
    assertThat(full.passed()).isFalse();
    List<Tuple> expected = new ArrayList<>();
    expected.add(tuple(Kind.CHECKPOINT_DIFFERS_FROM_WORM, fromId));
    expected.addAll(missingInDatabase(fromId + 1, 3));
    assertThat(issues(full)).containsExactlyInAnyOrderElementsOf(expected);
  }
}
