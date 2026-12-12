package io.github.okeimind.spikes.s2.verify;

import io.github.okeimind.spikes.s2.anchor.Checkpoint;
import io.github.okeimind.spikes.s2.anchor.Merkle;
import io.github.okeimind.spikes.s2.trail.AuditEvent;
import io.github.okeimind.spikes.s2.verify.Issue.Kind;
import io.github.okeimind.spikes.s2.verify.RootTimestampValidator.TimestampCheck;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Verifica a trilha em duas etapas.
 *
 * <p>Cadeia: recalcula o hash de cada evento a partir dos campos gravados e confere {@code seq}
 * contíguo a partir de 1, {@code prev_hash} igual ao hash recalculado do anterior e hash gravado
 * igual ao recalculado. Aponta o primeiro registro inválido.
 *
 * <p>Âncora: para cada checkpoint, confere ids contíguos, o conjunto de folhas, a raiz recalculada
 * com todas as folhas, o carimbo da raiz contra o TrustStore e a distância entre o {@code genTime}
 * do carimbo e o instante do checkpoint. Para cada folha do escopo, confere a prova de inclusão até
 * a raiz e compara a cabeça ancorada com o hash recalculado do evento no {@code seq} ancorado.
 *
 * <p>Uma reescrita completa e consistente da cadeia passa na primeira etapa e é pega na segunda: a
 * cabeça recalculada deixa de bater com a folha carimbada.
 */
public final class TrailVerifier {

  /**
   * @param compareAnchoredHeads compara a cabeça recalculada no {@code seq} ancorado com a folha, o
   *     que inclui apontar o evento ancorado que sumiu; desligar serve só ao controle negativo dos
   *     testes
   * @param maxStampDelay distância máxima entre o instante do checkpoint e o {@code genTime}
   */
  public record Options(boolean compareAnchoredHeads, Duration maxStampDelay) {

    public static Options defaults() {
      return new Options(true, Duration.ofMinutes(5));
    }
  }

  private final RootTimestampValidator timestampValidator;
  private final Options options;

  public TrailVerifier(RootTimestampValidator timestampValidator, Options options) {
    this.timestampValidator = Objects.requireNonNull(timestampValidator, "timestampValidator");
    this.options = Objects.requireNonNull(options, "options");
  }

  /** Verifica os escopos dados contra todos os checkpoints. */
  public VerificationReport verify(
      Map<String, List<AuditEvent>> eventsByScope, List<Checkpoint> checkpoints) {
    List<Issue> checkpointIssues = new ArrayList<>();
    Map<Long, List<Kind>> failuresById = new HashMap<>();
    long expectedId = 1;
    for (Checkpoint checkpoint : checkpoints) {
      if (checkpoint.id() != expectedId) {
        checkpointIssues.add(new Issue(Kind.CHECKPOINT_MISSING, null, 0, expectedId));
      }
      expectedId = checkpoint.id() + 1;
      List<Kind> failures = checkCheckpoint(checkpoint);
      failuresById.put(checkpoint.id(), failures);
      failures.forEach(kind -> checkpointIssues.add(new Issue(kind, null, 0, checkpoint.id())));
    }

    Map<String, ScopeReport> scopes = new LinkedHashMap<>();
    eventsByScope.forEach((scope, events) ->
        scopes.put(scope, verifyScope(scope, events, checkpoints, failuresById)));
    return new VerificationReport(checkpointIssues, scopes);
  }

  private List<Kind> checkCheckpoint(Checkpoint checkpoint) {
    List<Kind> failures = new ArrayList<>();
    List<Checkpoint.StoredLeaf> leaves = checkpoint.leaves();
    boolean leafSetValid = !leaves.isEmpty() && leaves.size() == checkpoint.leafCount();
    for (int i = 0; leafSetValid && i < leaves.size(); i++) {
      leafSetValid = leaves.get(i).index() == i;
    }
    if (!leafSetValid) {
      failures.add(Kind.LEAF_SET_INVALID);
    } else {
      byte[] recomputed = Merkle.root(leaves.stream().map(l -> l.leaf().hash()).toList());
      if (!Arrays.equals(recomputed, checkpoint.rootBytes())) {
        failures.add(Kind.ROOT_MISMATCH);
      }
    }

    TimestampCheck stamp = timestampValidator.check(checkpoint.tsaToken(), checkpoint.rootBytes());
    if (!stamp.valid()) {
      failures.add(Kind.TIMESTAMP_INVALID);
    }
    if (stamp.genTime() != null) {
      Duration distance = Duration.between(checkpoint.createdAt(), stamp.genTime()).abs();
      if (distance.compareTo(options.maxStampDelay()) > 0
          || !stamp.genTime().equals(checkpoint.tsaGenTime())) {
        failures.add(Kind.STAMP_TIME_MISMATCH);
      }
    }
    return failures;
  }

  private ScopeReport verifyScope(
      String scope,
      List<AuditEvent> events,
      List<Checkpoint> checkpoints,
      Map<Long, List<Kind>> failuresById) {
    List<Issue> issues = new ArrayList<>();
    Map<Long, String> recomputed = new HashMap<>();
    long expectedSeq = 1;
    @Nullable String previousHash = null;
    long lastSeq = 0;
    for (AuditEvent event : events) {
      if (!scope.equals(event.scope())) {
        issues.add(new Issue(Kind.SCOPE_MISMATCH, scope, event.seq(), 0));
      }
      if (event.seq() != expectedSeq) {
        issues.add(new Issue(Kind.SEQ_GAP, scope, Math.min(event.seq(), expectedSeq), 0));
      }
      if (!Objects.equals(event.prevHash(), previousHash)) {
        issues.add(new Issue(Kind.BROKEN_LINK, scope, event.seq(), 0));
      }
      String hash = event.recomputeHash();
      if (!hash.equals(event.hash())) {
        issues.add(new Issue(Kind.HASH_MISMATCH, scope, event.seq(), 0));
      }
      recomputed.put(event.seq(), hash);
      previousHash = hash;
      expectedSeq = event.seq() + 1;
      lastSeq = Math.max(lastSeq, event.seq());
    }

    long anchoredSeq = 0;
    for (Checkpoint checkpoint : checkpoints) {
      List<Kind> checkpointFailures = failuresById.getOrDefault(checkpoint.id(), List.of());
      for (Checkpoint.StoredLeaf stored : checkpoint.leaves()) {
        if (!scope.equals(stored.leaf().scope())) {
          continue;
        }
        long seq = stored.leaf().seq();
        anchoredSeq = Math.max(anchoredSeq, seq);
        checkpointFailures.forEach(
            kind -> issues.add(new Issue(kind, scope, seq, checkpoint.id())));
        boolean included =
            Merkle.verifyInclusion(
                stored.leaf().hash(),
                stored.index(),
                checkpoint.leafCount(),
                stored.proofBytes(),
                checkpoint.rootBytes());
        if (!included) {
          issues.add(new Issue(Kind.INCLUSION_PROOF_INVALID, scope, seq, checkpoint.id()));
        }
        if (!options.compareAnchoredHeads()) {
          continue;
        }
        String head = recomputed.get(seq);
        if (head == null) {
          issues.add(new Issue(Kind.ANCHORED_EVENT_MISSING, scope, seq, checkpoint.id()));
        } else if (!head.equals(stored.leaf().headHash())) {
          issues.add(new Issue(Kind.ANCHORED_HEAD_MISMATCH, scope, seq, checkpoint.id()));
        }
      }
    }
    return new ScopeReport(scope, lastSeq, anchoredSeq, issues);
  }
}
