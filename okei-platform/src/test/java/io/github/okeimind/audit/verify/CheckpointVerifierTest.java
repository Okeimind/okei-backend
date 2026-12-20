package io.github.okeimind.audit.verify;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.audit.AuditScope;
import io.github.okeimind.audit.verify.TrailSource.Checkpoint;
import io.github.okeimind.audit.verify.TrailSource.Leaf;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Regras do checkpoint sobre a trilha em memória, cada uma numa fixture própria com o controle que
 * passa antes: encadeamento, {@code checkpoint_hash}, contagem e índices, raiz com todas as folhas,
 * prova de cada folha, cabeça recalculada contra a folha, união dos escopos e âncora por ambiente.
 */
class CheckpointVerifierTest {

  private static final String PRODUCTION = "production";
  private static final String SANDBOX = "sandbox";

  private MemoryAnchor anchor;
  private List<AuditScope> scopes;

  /**
   * Sete escopos em produção e dois no sandbox; checkpoint 1 com os sete, mais eventos em dois
   * escopos e checkpoint 2, e um de batimento (3). No sandbox, checkpoints 1 e 2.
   */
  @BeforeEach
  void anchoredTrail() {
    anchor = new MemoryAnchor();
    scopes = new ArrayList<>();
    for (int i = 0; i < 7; i++) {
      AuditScope scope = AuditScope.envelope(UUID.randomUUID());
      scopes.add(scope);
      anchor.appendMany(PRODUCTION, scope, 3);
    }
    AuditScope sandboxScope = AuditScope.envelope(UUID.randomUUID());
    anchor.appendMany(SANDBOX, sandboxScope, 2);
    anchor.checkpoint(PRODUCTION);
    anchor.checkpoint(SANDBOX);
    anchor.clock.advance(Duration.ofMinutes(10));
    anchor.appendMany(PRODUCTION, scopes.get(0), 2);
    anchor.appendMany(PRODUCTION, scopes.get(3), 1);
    anchor.appendMany(SANDBOX, sandboxScope, 1);
    anchor.checkpoint(PRODUCTION);
    anchor.checkpoint(SANDBOX);
    anchor.clock.advance(Duration.ofHours(1));
    anchor.checkpoint(PRODUCTION);
    assertPasses(PRODUCTION);
    assertPasses(SANDBOX);
  }

  private VerificationReport assertPasses(String environment) {
    VerificationReport report = anchor.verify(environment);
    assertThat(report.checkpointFindings()).as("controle: checkpoints íntegros").isEmpty();
    assertThat(report.passed()).as("controle: %s íntegro", environment).isTrue();
    return report;
  }

  private Checkpoint row(String environment, long id) {
    return anchor.trail.checkpoints(environment).get(id);
  }

  private static List<Reason> reasonsOf(VerificationReport report, long checkpointId) {
    return report.checkpointFindings().stream()
        .filter(f -> f.checkpointId() == checkpointId)
        .flatMap(f -> f.reasons().stream())
        .toList();
  }

  private static Set<Reason> scopeReasons(VerificationReport report) {
    Set<Reason> reasons = new HashSet<>();
    report.scopes().forEach(s -> s.findings().forEach(f -> reasons.add(f.reason())));
    return reasons;
  }

  /** Linha com cabeçalho trocado, {@code checkpoint_hash} recalculado e carimbo novo. */
  private Checkpoint resealed(
      String environment, Checkpoint row, int leafCount, String merkleRoot, @Nullable String prev) {
    CheckpointHeader header =
        new CheckpointHeader(environment, row.id(), row.createdAt(), leafCount, merkleRoot, prev);
    byte[] token = anchor.stamps.stamp(header.hash(), row.createdAt());
    return new Checkpoint(
        row.id(),
        row.createdAt(),
        leafCount,
        merkleRoot,
        prev,
        header.hash(),
        token,
        TestStamps.genTimeOf(token));
  }

  // Encadeamento

  @Test
  void alteredPreviousCheckpointHashBreaksTheChain() {
    Checkpoint second = row(PRODUCTION, 2);
    anchor.replace(
        PRODUCTION,
        resealed(PRODUCTION, second, second.leafCount(), second.merkleRoot(), "ab".repeat(32)));

    VerificationReport report = anchor.verify(PRODUCTION);

    assertThat(reasonsOf(report, 2)).containsExactly(Reason.PREV_CHECKPOINT_MISMATCH);
    assertThat(report.passed()).isFalse();
  }

  @Test
  void previousCheckpointAlteredAfterTheNextWasStampedBreaksTheNext() {
    Checkpoint first = row(PRODUCTION, 1);
    Checkpoint forged =
        new Checkpoint(
            first.id(),
            first.createdAt().plusSeconds(1),
            first.leafCount(),
            first.merkleRoot(),
            null,
            first.checkpointHash(),
            first.tsaToken(),
            first.tsaGenTime());
    CheckpointHeader header =
        new CheckpointHeader(
            PRODUCTION, 1, forged.createdAt(), forged.leafCount(), forged.merkleRoot(), null);
    byte[] token = anchor.stamps.stamp(header.hash(), forged.createdAt());
    anchor.replace(
        PRODUCTION,
        new Checkpoint(
            1,
            forged.createdAt(),
            forged.leafCount(),
            forged.merkleRoot(),
            null,
            header.hash(),
            token,
            TestStamps.genTimeOf(token)));

    VerificationReport report = anchor.verify(PRODUCTION);

    assertThat(reasonsOf(report, 1)).isEmpty();
    assertThat(reasonsOf(report, 2)).containsExactly(Reason.PREV_CHECKPOINT_MISMATCH);
  }

  @Test
  void checkpointHashThatDoesNotMatchTheHeaderFails() {
    Checkpoint second = row(PRODUCTION, 2);
    anchor.replace(
        PRODUCTION,
        new Checkpoint(
            2,
            second.createdAt(),
            second.leafCount(),
            second.merkleRoot(),
            second.prevCheckpointHash(),
            "cd".repeat(32),
            second.tsaToken(),
            second.tsaGenTime()));

    VerificationReport report = anchor.verify(PRODUCTION);

    assertThat(reasonsOf(report, 2)).contains(Reason.CHECKPOINT_HASH_MISMATCH);
    // O carimbo vale para o cabeçalho recalculado, que não mudou
    assertThat(reasonsOf(report, 2)).doesNotContain(Reason.STAMP_DIGEST_MISMATCH);
  }

  @Test
  void missingCheckpointIdFailsByTheIdThatIsMissing() {
    anchor.trail.checkpoints(PRODUCTION).remove(2L);
    anchor.trail.leaves(PRODUCTION).removeIf(leaf -> leaf.checkpointId() == 2);

    VerificationReport report = anchor.verify(PRODUCTION);

    assertThat(reasonsOf(report, 2)).containsExactly(Reason.CHECKPOINT_MISSING);
    assertThat(report.passed()).isFalse();
  }

  // Conjunto de folhas e raiz

  @Test
  void leafRowMissingWithTheCountKeptFailsOnTheCount() {
    Leaf last = anchor.leafOf(PRODUCTION, 1, AnchorLeaf.sorted(heads1()).getLast().scope());
    anchor.trail.leaves(PRODUCTION).remove(last);

    VerificationReport report = anchor.verify(PRODUCTION);

    assertThat(reasonsOf(report, 1)).containsExactly(Reason.LEAF_SET_INVALID);
  }

  /**
   * Uma folha a menos e todas as provas válidas: com a contagem mantida, reprova na contagem; com a
   * contagem baixada e o cabeçalho carimbado de novo, reprova na raiz, porque a raiz recalculada
   * com as seis folhas não é a gravada.
   */
  @Test
  void oneLeafLessWithValidProofsFailsOnTheRootAndTheCount() {
    Checkpoint first = row(PRODUCTION, 1);
    assertThat(first.leafCount()).isEqualTo(7);
    Leaf last = anchor.leafOf(PRODUCTION, 1, AnchorLeaf.sorted(heads1()).getLast().scope());
    anchor.trail.leaves(PRODUCTION).remove(last);
    anchor.replace(PRODUCTION, resealed(PRODUCTION, first, 6, first.merkleRoot(), null));
    // O segundo aponta o primeiro carimbado de novo, para isolar a regra da raiz
    Checkpoint second = row(PRODUCTION, 2);
    anchor.replace(
        PRODUCTION,
        resealed(
            PRODUCTION,
            second,
            second.leafCount(),
            second.merkleRoot(),
            row(PRODUCTION, 1).checkpointHash()));
    Checkpoint third = row(PRODUCTION, 3);
    anchor.replace(
        PRODUCTION,
        resealed(
            PRODUCTION,
            third,
            third.leafCount(),
            third.merkleRoot(),
            row(PRODUCTION, 2).checkpointHash()));

    VerificationReport report = anchor.verify(PRODUCTION);

    assertThat(reasonsOf(report, 1)).containsExactly(Reason.ROOT_MISMATCH);
    assertThat(reasonsOf(report, 2)).isEmpty();
  }

  @Test
  void repeatedLeafIndexFailsTheLeafSet() {
    List<Leaf> leaves = anchor.trail.leaves(PRODUCTION);
    Leaf second =
        leaves.stream()
            .filter(l -> l.checkpointId() == 1 && l.index() == 1)
            .findFirst()
            .orElseThrow();
    anchor.replaceLeaf(
        PRODUCTION,
        second,
        new Leaf(1, 0, second.scope(), second.seq(), second.headHash(), second.proof()));

    VerificationReport report = anchor.verify(PRODUCTION);

    assertThat(reasonsOf(report, 1)).containsExactly(Reason.LEAF_SET_INVALID);
  }

  @Test
  void rootSwappedWithTheLeavesIntactFailsOnTheRoot() {
    Checkpoint first = row(PRODUCTION, 1);
    anchor.replace(
        PRODUCTION, resealed(PRODUCTION, first, first.leafCount(), "ef".repeat(32), null));

    VerificationReport report = anchor.verify(PRODUCTION);

    assertThat(reasonsOf(report, 1)).contains(Reason.ROOT_MISMATCH);
    assertThat(scopeReasons(report)).contains(Reason.INCLUSION_PROOF_INVALID);
  }

  /** Folha trocada e checkpoint refeito em volta dela (raiz, provas, cabeçalho e carimbo). */
  @Test
  void leafSwappedWithTheRootRebuiltFailsOnTheAnchoredHead() {
    List<AnchorLeaf> heads = new ArrayList<>(heads1());
    AnchorLeaf target = heads.get(2);
    heads.set(2, new AnchorLeaf(target.scope(), target.seq(), "aa".repeat(32)));
    Checkpoint first = row(PRODUCTION, 1);
    CheckpointBuilder.Built rebuilt =
        CheckpointBuilder.build(
            anchor.stamps, PRODUCTION, 1, first.createdAt(), first.createdAt(), null, heads);
    anchor.put(PRODUCTION, rebuilt);
    anchor.replace(
        PRODUCTION,
        resealed(
            PRODUCTION,
            row(PRODUCTION, 2),
            row(PRODUCTION, 2).leafCount(),
            row(PRODUCTION, 2).merkleRoot(),
            rebuilt.row().checkpointHash()));
    anchor.replace(
        PRODUCTION,
        resealed(
            PRODUCTION,
            row(PRODUCTION, 3),
            0,
            row(PRODUCTION, 3).merkleRoot(),
            row(PRODUCTION, 2).checkpointHash()));

    VerificationReport report = anchor.verify(PRODUCTION);

    assertThat(report.checkpointFindings()).isEmpty();
    ScopeResult attacked = report.scope(target.scope()).orElseThrow();
    assertThat(attacked.findings())
        .extracting(Finding::reason)
        .containsExactly(Reason.ANCHORED_HEAD_MISMATCH);
    assertThat(attacked.statusOf(target.seq())).isEqualTo(EventStatus.FAILED);
    assertThat(report.totals().failedScopes()).isEqualTo(1);
  }

  @Test
  void proofOfAnotherLeafFailsTheInclusionProof() {
    List<Leaf> leaves = anchor.trail.leaves(PRODUCTION);
    Leaf zero =
        leaves.stream()
            .filter(l -> l.checkpointId() == 1 && l.index() == 0)
            .findFirst()
            .orElseThrow();
    Leaf one =
        leaves.stream()
            .filter(l -> l.checkpointId() == 1 && l.index() == 1)
            .findFirst()
            .orElseThrow();
    anchor.replaceLeaf(
        PRODUCTION, zero, new Leaf(1, 0, zero.scope(), zero.seq(), zero.headHash(), one.proof()));

    VerificationReport report = anchor.verify(PRODUCTION);

    assertThat(report.checkpointFindings()).isEmpty();
    assertThat(report.scope(zero.scope()).orElseThrow().findings())
        .extracting(Finding::reason)
        .containsExactly(Reason.INCLUSION_PROOF_INVALID);
  }

  // União dos escopos

  @Test
  void scopeDeletedEntirelyFailsByItsLeafEvenWhenTheCallerAsksOnlyForTheOthers() {
    AuditScope deleted = scopes.get(5);
    List<AuditScope> remaining = new ArrayList<>(scopes);
    remaining.remove(deleted);
    VerificationReport control = anchor.verifier().verify(PRODUCTION, ScopeSelection.of(remaining));
    assertThat(control.passed()).isTrue();
    assertThat(control.totals().scopes()).isEqualTo(7);

    anchor.trail.events(PRODUCTION, deleted).clear();
    anchor.trail.heads(PRODUCTION).remove(deleted);

    for (ScopeSelection selection :
        List.of(ScopeSelection.of(remaining), ScopeSelection.all(), ScopeSelection.of(List.of()))) {
      VerificationReport report = anchor.verifier().verify(PRODUCTION, selection);
      assertThat(report.passed()).isFalse();
      assertThat(report.scope(deleted).orElseThrow().findings())
          .extracting(Finding::reason)
          .containsExactly(Reason.ANCHORED_EVENT_MISSING);
    }
  }

  // Âncora por ambiente

  @Test
  void leafOfASandboxScopeInsideAProductionCheckpointAndTheInverseFail() {
    AuditScope sandboxScope =
        anchor.trail.heads(SANDBOX).keySet().stream().findFirst().orElseThrow();
    AuditScope productionScope = scopes.get(1);
    TrailSource.Head sandboxHead = anchor.trail.heads(SANDBOX).get(sandboxScope);
    TrailSource.Head productionHead = anchor.trail.heads(PRODUCTION).get(productionScope);

    MemoryAnchor production = anchor;
    production.clock.advance(Duration.ofMinutes(5));
    production.checkpoint(
        PRODUCTION,
        List.of(new AnchorLeaf(sandboxScope, sandboxHead.lastSeq(), sandboxHead.lastHash())));
    production.checkpoint(
        SANDBOX,
        List.of(
            new AnchorLeaf(productionScope, productionHead.lastSeq(), productionHead.lastHash())));

    for (String environment : List.of(PRODUCTION, SANDBOX)) {
      VerificationReport report = anchor.verify(environment);
      assertThat(report.checkpointFindings()).isEmpty();
      assertThat(report.passed()).isFalse();
      assertThat(scopeReasons(report)).containsExactly(Reason.LEAF_FROM_OTHER_ENVIRONMENT);
    }
  }

  /**
   * A linha de um checkpoint do sandbox, com o ambiente trocado para produção, no lugar do
   * checkpoint de mesmo id: o hash recalculado com o ambiente não confere com o gravado nem com o
   * resumo do carimbo.
   */
  @Test
  void sandboxCheckpointRowMovedToProductionFailsOnTheHashAndTheStamp() {
    Checkpoint sandboxSecond = row(SANDBOX, 2);
    anchor.replace(PRODUCTION, sandboxSecond);
    anchor.trail.leaves(PRODUCTION).removeIf(leaf -> leaf.checkpointId() == 2);
    anchor.trail.leaves(SANDBOX).stream()
        .filter(leaf -> leaf.checkpointId() == 2)
        .forEach(leaf -> anchor.trail.leaves(PRODUCTION).add(leaf));

    VerificationReport report = anchor.verify(PRODUCTION);

    assertThat(reasonsOf(report, 2))
        .contains(Reason.CHECKPOINT_HASH_MISMATCH, Reason.STAMP_DIGEST_MISMATCH);
  }

  @Test
  void verifyingOneEnvironmentReadsNoCheckpointNorLeafOfTheOther() {
    RecordingSource recording = new RecordingSource(anchor.trail);
    for (String environment : List.of(PRODUCTION, SANDBOX)) {
      recording.environments.clear();
      VerificationReport report =
          new AuditVerifier(recording, VerifierOptions.defaults(), anchor.clock)
              .verify(environment, ScopeSelection.all());
      assertThat(report.passed()).isTrue();
      assertThat(recording.environments).containsOnly(environment);
    }
  }

  private List<AnchorLeaf> heads1() {
    return anchor.trail.leaves(PRODUCTION).stream()
        .filter(l -> l.checkpointId() == 1)
        .map(l -> new AnchorLeaf(l.scope(), l.seq(), l.headHash()))
        .toList();
  }

  /** Guarda o ambiente de cada leitura de checkpoint, de folha e de escopo das folhas. */
  static final class RecordingSource extends DelegatingSource {

    final Set<String> environments = new HashSet<>();

    RecordingSource(TrailSource delegate) {
      super(delegate);
    }

    @Override
    public List<AuditScope> leafScopes(String environment, @Nullable AuditScope after, int limit) {
      environments.add(environment);
      return super.leafScopes(environment, after, limit);
    }

    @Override
    public @Nullable String eventHash(String environment, AuditScope scope, long seq) {
      environments.add(environment);
      return super.eventHash(environment, scope, seq);
    }

    @Override
    public List<Checkpoint> checkpoints(String environment, long afterId, int limit) {
      environments.add(environment);
      return super.checkpoints(environment, afterId, limit);
    }

    @Override
    public List<Leaf> checkpointLeaves(
        String environment, long checkpointId, @Nullable Leaf after, int limit) {
      environments.add(environment);
      return super.checkpointLeaves(environment, checkpointId, after, limit);
    }

    @Override
    public List<Leaf> scopeLeaves(
        String environment, AuditScope scope, @Nullable Leaf after, int limit) {
      environments.add(environment);
      return super.scopeLeaves(environment, scope, after, limit);
    }
  }
}
