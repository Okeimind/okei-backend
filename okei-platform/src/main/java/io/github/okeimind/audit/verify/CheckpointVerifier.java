package io.github.okeimind.audit.verify;

import io.github.okeimind.audit.verify.TrailSource.Checkpoint;
import io.github.okeimind.audit.verify.TrailSource.Leaf;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * Cadeia de checkpoints de um ambiente, lida em páginas por id. Para cada checkpoint confere:
 *
 * <ul>
 *   <li>ids contíguos a partir de 1 no ambiente ({@link Reason#CHECKPOINT_MISSING});
 *   <li>{@code checkpoint_hash} igual a {@code SHA-256(JCS(cabeçalho))}, com o ambiente no
 *       cabeçalho;
 *   <li>{@code prev_checkpoint_hash} igual ao hash recalculado do anterior do mesmo ambiente, nulo
 *       só no primeiro;
 *   <li>o conjunto de folhas: contagem igual a {@code leaf_count} e índices de 0 a n-1 sem repetir;
 *   <li>a raiz recalculada com todas as folhas, em ordem de índice;
 *   <li>o carimbo: legível, com o resumo do {@code checkpoint_hash} recalculado, {@code
 *       tsa_gen_time} igual ao {@code genTime} do token e o {@code genTime} na janela;
 *   <li>o {@code genTime} crescente com o id e a lacuna entre consecutivos.
 * </ul>
 *
 * <p>Guarda de cada checkpoint só o que a verificação dos escopos precisa (contagem, raiz, {@code
 * genTime}, motivos e se veio depois de uma lacuna); as folhas de um checkpoint são lidas, usadas
 * para a raiz e descartadas.
 */
final class CheckpointVerifier {

  /** O que a verificação dos escopos precisa saber de cada checkpoint. */
  record State(
      long id,
      int leafCount,
      byte[] root,
      @Nullable Instant genTime,
      List<Reason> reasons,
      boolean afterGap) {

    State {
      reasons = List.copyOf(reasons);
    }

    boolean conforms() {
      return reasons.isEmpty();
    }
  }

  /** Resultado da cadeia de checkpoints do ambiente. */
  record Outcome(
      Map<Long, State> states,
      List<CheckpointFinding> findings,
      long failedCount,
      List<AnchorGap> gaps,
      long gapCount,
      long checkpointCount,
      boolean complete) {}

  private final TrailSource source;
  private final VerifierOptions options;
  private final GenTimeRules rules;
  private final @Nullable CheckpointEvidence evidence;

  CheckpointVerifier(TrailSource source, VerifierOptions options) {
    this(source, options, null);
  }

  /**
   * Com {@code evidence}, os motivos achados fora do banco entram no checkpoint de mesmo id, e o id
   * sem linha no banco sai como achado próprio (verificação completa).
   */
  CheckpointVerifier(
      TrailSource source, VerifierOptions options, @Nullable CheckpointEvidence evidence) {
    this.source = Objects.requireNonNull(source, "source");
    this.options = Objects.requireNonNull(options, "options");
    this.rules = new GenTimeRules(options);
    this.evidence = evidence;
  }

  private List<Reason> external(long id) {
    return evidence == null ? List.of() : evidence.reasons(id);
  }

  private static void merge(List<Reason> reasons, List<Reason> more) {
    for (Reason reason : more) {
      if (!reasons.contains(reason)) {
        reasons.add(reason);
      }
    }
  }

  Outcome verify(String environment, Deadline deadline) {
    Map<Long, State> states = new HashMap<>();
    List<CheckpointFinding> findings = new ArrayList<>();
    List<AnchorGap> gaps = new ArrayList<>();
    long failed = 0;
    long gapCount = 0;
    long count = 0;
    long expectedId = 1;
    @Nullable String previousHash = null;
    @Nullable Instant previousGenTime = null;
    long previousId = 0;
    long afterId = 0;
    java.util.Set<Long> seen = new java.util.HashSet<>();
    while (true) {
      if (deadline.expired()) {
        return new Outcome(states, findings, failed, gaps, gapCount, count, false);
      }
      List<Checkpoint> page = source.checkpoints(environment, afterId, options.pageSize());
      for (Checkpoint checkpoint : page) {
        count++;
        afterId = checkpoint.id();
        boolean contiguous = checkpoint.id() == expectedId;
        for (long missing = expectedId; missing < checkpoint.id(); missing++) {
          failed++;
          List<Reason> missingReasons = new ArrayList<>(List.of(Reason.CHECKPOINT_MISSING));
          merge(missingReasons, external(missing));
          seen.add(missing);
          add(findings, new CheckpointFinding(missing, missingReasons));
        }
        seen.add(checkpoint.id());
        List<Reason> reasons = new ArrayList<>();
        CheckpointHeader header =
            new CheckpointHeader(
                environment,
                checkpoint.id(),
                checkpoint.createdAt(),
                checkpoint.leafCount(),
                checkpoint.merkleRoot(),
                checkpoint.prevCheckpointHash());
        String recomputed = header.hash();
        if (!recomputed.equals(checkpoint.checkpointHash())) {
          reasons.add(Reason.CHECKPOINT_HASH_MISMATCH);
        }
        if (contiguous && !Objects.equals(checkpoint.prevCheckpointHash(), previousHash)) {
          reasons.add(Reason.PREV_CHECKPOINT_MISMATCH);
        }
        byte[] root = parseRoot(checkpoint.merkleRoot());
        checkLeaves(environment, checkpoint, root, reasons);
        Instant genTime = checkStamp(checkpoint, recomputed, reasons);
        merge(reasons, external(checkpoint.id()));
        boolean afterGap = false;
        if (previousGenTime != null && genTime != null) {
          if (rules.outOfOrder(previousGenTime, genTime)) {
            reasons.add(Reason.GEN_TIME_OUT_OF_ORDER);
          } else {
            Optional<java.time.Duration> gap = rules.gap(previousGenTime, genTime);
            if (gap.isPresent()) {
              afterGap = true;
              gapCount++;
              if (gaps.size() < options.maxListedFindings()) {
                gaps.add(new AnchorGap(previousId, checkpoint.id(), gap.get()));
              }
            }
          }
        }
        if (!reasons.isEmpty()) {
          failed++;
          add(findings, new CheckpointFinding(checkpoint.id(), reasons));
        }
        states.put(
            checkpoint.id(),
            new State(checkpoint.id(), checkpoint.leafCount(), root, genTime, reasons, afterGap));
        expectedId = checkpoint.id() + 1;
        previousHash = recomputed;
        previousGenTime = genTime;
        previousId = checkpoint.id();
      }
      if (page.size() < options.pageSize()) {
        if (evidence != null) {
          // Ids sem linha no banco depois da última, como o último checkpoint apagado
          for (long id : evidence.ids()) {
            if (!seen.contains(id)) {
              failed++;
              add(findings, new CheckpointFinding(id, evidence.reasons(id)));
            }
          }
        }
        return new Outcome(states, findings, failed, gaps, gapCount, count, true);
      }
    }
  }

  private void add(List<CheckpointFinding> findings, CheckpointFinding finding) {
    if (findings.size() < options.maxListedFindings()) {
      findings.add(finding);
    }
  }

  /** Conjunto de folhas e raiz recalculada com todas elas, em ordem de índice. */
  private void checkLeaves(
      String environment, Checkpoint checkpoint, byte[] root, List<Reason> reasons) {
    List<byte[]> hashes = new ArrayList<>();
    boolean valid = true;
    @Nullable Leaf after = null;
    while (true) {
      List<Leaf> page =
          source.checkpointLeaves(environment, checkpoint.id(), after, options.pageSize());
      for (Leaf leaf : page) {
        if (leaf.index() != hashes.size()) {
          valid = false;
        }
        hashes.add(new AnchorLeaf(leaf.scope(), leaf.seq(), leaf.headHash()).hash());
        after = leaf;
      }
      if (page.size() < options.pageSize()) {
        break;
      }
    }
    if (!valid || hashes.size() != checkpoint.leafCount()) {
      reasons.add(Reason.LEAF_SET_INVALID);
    } else if (!java.security.MessageDigest.isEqual(Merkle.root(hashes), root)) {
      reasons.add(Reason.ROOT_MISMATCH);
    }
  }

  /** Confere o carimbo e devolve o {@code genTime} do token, quando legível. */
  private @Nullable Instant checkStamp(
      Checkpoint checkpoint, String recomputedHash, List<Reason> reasons) {
    Optional<StampReader.Stamp> stamp = StampReader.read(checkpoint.tsaToken(), recomputedHash);
    if (stamp.isEmpty()) {
      reasons.add(Reason.STAMP_INVALID);
      return null;
    }
    if (!stamp.get().digestMatches()) {
      reasons.add(Reason.STAMP_DIGEST_MISMATCH);
    }
    Instant genTime = stamp.get().genTime();
    if (!genTime.equals(checkpoint.tsaGenTime())
        || !rules.withinWindow(checkpoint.createdAt(), genTime)) {
      reasons.add(Reason.STAMP_TIME_MISMATCH);
    }
    return genTime;
  }

  private static byte[] parseRoot(String merkleRoot) {
    try {
      byte[] root = HexFormat.of().parseHex(merkleRoot);
      return root.length == Merkle.HASH_LENGTH ? root : new byte[0];
    } catch (IllegalArgumentException e) {
      return new byte[0];
    }
  }
}
