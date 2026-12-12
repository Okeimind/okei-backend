package io.github.okeimind.spikes.s2.anchor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.groups.Tuple.tuple;

import io.github.okeimind.spikes.s2.AnchorPki;
import io.github.okeimind.spikes.s2.DatabaseAttacker.Times;
import io.github.okeimind.spikes.s2.SimulatedClock;
import io.github.okeimind.spikes.s2.verify.Issue;
import io.github.okeimind.spikes.s2.verify.Issue.Kind;
import io.github.okeimind.spikes.s2.verify.VerificationReport;
import io.github.okeimind.spikes.s2.verify.VerificationReport.Limitation;
import io.github.okeimind.spikes.s2.verify.VerificationReport.Mode;
import io.github.okeimind.spikes.s2.worm.WormTestAccess;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.assertj.core.groups.Tuple;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Verificação completa a partir da WORM: ids contíguos, igualdade nos dois sentidos entre as chaves
 * e as linhas, a versão mais antiga vale e uma segunda versão reprova.
 */
class WormVerificationIT {

  private static final Instant START = Instant.parse("2026-12-09T09:00:00Z");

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

  /** Escopo com três checkpoints, dois eventos cada, e um checkpoint de batimento. */
  @BeforeEach
  void setUp() throws Exception {
    clock.set(START);
    f = new AnchorFixture(clock, tsa);
    scope = f.newScopeWithEvents(2);
    f.checkpoint().orElseThrow();
    for (int i = 0; i < 2; i++) {
      f.append(scope, 2);
      f.checkpoint().orElseThrow();
    }
    clock.advance(Duration.ofHours(1));
    assertThat(f.checkpoint().orElseThrow().leafCount()).isZero();
  }

  private static List<Tuple> issues(VerificationReport report) {
    return report.checkpointIssues().stream().map(i -> tuple(i.kind(), i.checkpointId())).toList();
  }

  @Test
  void intactTrailAndCheckpointsPassAndOnlyTheDatabaseModeDeclaresWhatItDoesNotCover()
      throws Exception {
    VerificationReport full = f.verifyFull(scope);
    assertThat(full.passed()).isTrue();
    assertThat(full.mode()).isEqualTo(Mode.FULL);
    assertThat(full.notCovered()).isEmpty();
    assertThat(full.scope(scope).anchoredSeq()).isEqualTo(6);
    assertThat(f.worm.ids()).containsExactly(1L, 2L, 3L, 4L);

    VerificationReport databaseOnly = f.verify(f.verifier, scope);
    assertThat(databaseOnly.passed()).isTrue();
    assertThat(databaseOnly.mode()).isEqualTo(Mode.DATABASE_ONLY);
    assertThat(databaseOnly.notCovered())
        .containsExactly(Limitation.RESTAMPED_CHECKPOINT, Limitation.DELETED_LAST_CHECKPOINTS);
  }

  @Test
  void rowMissingInTheDatabaseFails() throws Exception {
    f.attacker.deleteCheckpoint(4);
    assertThat(f.verify(f.verifier, scope).passed()).isTrue();

    VerificationReport report = f.verifyFull(scope);
    assertThat(report.passed()).isFalse();
    assertThat(issues(report)).containsExactly(tuple(Kind.CHECKPOINT_MISSING_IN_DATABASE, 4L));

    f.attacker.deleteCheckpoint(2);
    assertThat(issues(f.verifyFull(scope)))
        .containsExactlyInAnyOrder(
            tuple(Kind.CHECKPOINT_MISSING_IN_DATABASE, 2L),
            tuple(Kind.CHECKPOINT_MISSING_IN_DATABASE, 4L),
            tuple(Kind.CHECKPOINT_MISSING, 2L));
  }

  @Test
  void rowWithoutAKeyInTheWormFails() throws Exception {
    f.append(scope, 1);
    // Linha gravada só no banco, pelo checkpointer sem a WORM
    Checkpoint extra = f.run(Checkpointer.withoutWorm(tsa.stamper(), clock)).written();
    assertThat(extra).isNotNull();
    assertThat(extra.id()).isEqualTo(5);
    assertThat(f.verify(f.verifier, scope).passed()).isTrue();

    VerificationReport report = f.verifyFull(scope);
    assertThat(report.passed()).isFalse();
    assertThat(issues(report)).containsExactly(tuple(Kind.CHECKPOINT_MISSING_IN_WORM, 5L));
  }

  @Test
  void keysThatAreNotContiguousFail() throws Exception {
    // Uma chave fora da sequência, gravada sem passar pelo job
    Checkpoint last = f.worm.oldest(4);
    f.wormStore.putIfAbsent(f.worm.key(6), CheckpointWorm.encode(last));

    VerificationReport report = f.verifyFull(scope);
    assertThat(report.passed()).isFalse();
    assertThat(issues(report))
        .containsExactly(
            tuple(Kind.WORM_KEY_MISSING, 5L), tuple(Kind.CHECKPOINT_MISSING_IN_DATABASE, 6L));
  }

  @Test
  void secondVersionInACheckpointKeyFailsEvenWithTheRowEqualToTheOldest() throws Exception {
    Checkpoint row = f.checkpoints().get(1);
    WormTestAccess.appendVersion(f.wormStore, f.worm.key(2), CheckpointWorm.encode(row));
    assertThat(f.worm.versions(2)).hasSize(2);
    assertThat(f.verify(f.verifier, scope).passed()).isTrue();

    VerificationReport report = f.verifyFull(scope);
    assertThat(report.passed()).isFalse();
    assertThat(issues(report)).containsExactly(tuple(Kind.WORM_EXTRA_VERSION, 2L));
  }

  @Test
  void rowEqualToTheSecondVersionAndDifferentFromTheFirstFails() throws Exception {
    // A cadeia é reescrita, o checkpoint 2 é refeito e carimbado de novo, e o objeto refeito vira
    // a segunda versão da chave, com a linha apontando para ela
    f.alterEventConsistently(scope, 3);
    f.attacker.forgeCheckpoints(
        2, 4, tsa.stamper(), clock, c -> new Times(c.createdAt(), c.createdAt().plusSeconds(60)));
    for (Checkpoint forged : f.checkpoints().subList(1, 4)) {
      String version =
          WormTestAccess.appendVersion(
              f.wormStore, f.worm.key(forged.id()), CheckpointWorm.encode(forged));
      f.attacker.setWormVersionId(forged.id(), version);
    }
    assertThat(f.verify(f.verifier, scope).passed()).isTrue();

    VerificationReport report = f.verifyFull(scope);
    assertThat(report.passed()).isFalse();
    assertThat(issues(report))
        .containsExactly(
            tuple(Kind.WORM_EXTRA_VERSION, 2L),
            tuple(Kind.CHECKPOINT_DIFFERS_FROM_WORM, 2L),
            tuple(Kind.WORM_EXTRA_VERSION, 3L),
            tuple(Kind.CHECKPOINT_DIFFERS_FROM_WORM, 3L),
            tuple(Kind.WORM_EXTRA_VERSION, 4L),
            tuple(Kind.CHECKPOINT_DIFFERS_FROM_WORM, 4L));
    assertThat(report.scope(scope).issues()).extracting(Issue::kind).isNotEmpty();
  }
}
