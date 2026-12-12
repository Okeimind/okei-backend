package io.github.okeimind.spikes.s2.verify;

import io.github.okeimind.spikes.s2.anchor.Checkpoint;
import io.github.okeimind.spikes.s2.anchor.CheckpointWorm;
import io.github.okeimind.spikes.s2.anchor.Merkle;
import io.github.okeimind.spikes.s2.trail.AuditEvent;
import io.github.okeimind.spikes.s2.verify.Issue.Kind;
import io.github.okeimind.spikes.s2.verify.RootTimestampValidator.TimestampCheck;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import org.jspecify.annotations.Nullable;

/**
 * Verifica a trilha em duas etapas.
 *
 * <p>Cadeia: recalcula o hash de cada evento a partir dos campos gravados e confere {@code seq}
 * contíguo a partir de 1, {@code prev_hash} igual ao hash recalculado do anterior e hash gravado
 * igual ao recalculado. Aponta o primeiro registro inválido.
 *
 * <p>Âncora: para cada checkpoint, confere ids contíguos, o {@code checkpoint_hash} recalculado do
 * cabeçalho, o encadeamento ({@code prev_checkpoint_hash} igual ao {@code checkpoint_hash}
 * recalculado do anterior, nulo só no primeiro), o conjunto de folhas (zero folhas no checkpoint de
 * batimento), a raiz recalculada com todas as folhas, o carimbo do {@code checkpoint_hash} contra o
 * TrustStore e a distância entre o {@code genTime} do carimbo e o instante do checkpoint, até a
 * tolerância, para antes ou para depois. Entre checkpoints consecutivos, o {@code genTime} precisa
 * crescer com o id, e um intervalo acima de {@link Options#maxInterval()} entra no relatório como
 * lacuna, sem reprovar. Para cada folha do escopo, confere a prova de inclusão até a raiz e compara
 * a cabeça ancorada com o hash recalculado do evento no {@code seq} ancorado.
 *
 * <p>Uma reescrita completa e consistente da cadeia passa na primeira etapa e é pega na segunda: a
 * cabeça recalculada deixa de bater com a folha carimbada.
 */
public final class TrailVerifier {

  /**
   * @param compareAnchoredHeads compara a cabeça recalculada no {@code seq} ancorado com a folha, o
   *     que inclui apontar o evento ancorado que sumiu; desligar serve só ao controle negativo dos
   *     testes
   * @param maxStampDelay tolerância do {@code genTime}: distância máxima, para antes ou para
   *     depois, entre o {@code genTime} e o instante do checkpoint; fora disso, reprova
   * @param maxInterval intervalo máximo entre os {@code genTime} de checkpoints consecutivos; acima
   *     dele, o relatório mostra uma lacuna, que não reprova sozinha
   */
  public record Options(
      boolean compareAnchoredHeads, Duration maxStampDelay, Duration maxInterval) {

    /** Valores do spike: 5 minutos de tolerância e 1 h + 15 min entre checkpoints. */
    public static Options defaults() {
      return new Options(true, Duration.ofMinutes(5), Duration.ofMinutes(75));
    }

    public Options withCompareAnchoredHeads(boolean compare) {
      return new Options(compare, maxStampDelay, maxInterval);
    }

    public Options withMaxStampDelay(Duration delay) {
      return new Options(compareAnchoredHeads, delay, maxInterval);
    }
  }

  private final RootTimestampValidator timestampValidator;
  private final Options options;

  public TrailVerifier(RootTimestampValidator timestampValidator, Options options) {
    this.timestampValidator = Objects.requireNonNull(timestampValidator, "timestampValidator");
    this.options = Objects.requireNonNull(options, "options");
  }

  /**
   * Modo só com o banco: verifica os escopos dados contra os checkpoints do banco. Serve ao
   * diagnóstico; o relatório diz o que este modo não cobre.
   */
  public VerificationReport verify(
      Map<String, List<AuditEvent>> eventsByScope, List<Checkpoint> checkpoints) {
    return check(
        eventsByScope,
        checkpoints,
        new ArrayList<>(),
        new HashMap<>(),
        VerificationReport.Mode.DATABASE_ONLY);
  }

  /**
   * Verificação completa: parte da listagem da WORM e exige igualdade nos dois sentidos antes das
   * conferências do modo só com o banco.
   *
   * <ul>
   *   <li>os ids das chaves de {@code checkpoints/} são contíguos, de 1 até a última chave;
   *   <li>toda chave tem uma só versão, e vale a mais antiga;
   *   <li>toda chave tem linha no banco, igual à versão mais antiga da chave;
   *   <li>toda linha do banco tem chave na WORM.
   * </ul>
   */
  public VerificationReport verifyAgainstWorm(
      Map<String, List<AuditEvent>> eventsByScope,
      List<Checkpoint> checkpoints,
      CheckpointWorm worm) {
    List<Issue> issues = new ArrayList<>();
    Map<Long, List<Kind>> failuresById = new TreeMap<>();
    Map<Long, Checkpoint> rows = new HashMap<>();
    checkpoints.forEach(row -> rows.put(row.id(), row));

    List<Long> wormIds = worm.ids();
    long expectedId = 1;
    for (long id : wormIds) {
      for (; expectedId < id; expectedId++) {
        issues.add(new Issue(Kind.WORM_KEY_MISSING, null, 0, expectedId));
      }
      expectedId = id + 1;
      List<CheckpointWorm.StoredVersion> versions = worm.versions(id);
      if (versions.size() > 1) {
        fail(failuresById, id, Kind.WORM_EXTRA_VERSION);
      }
      Checkpoint row = rows.get(id);
      if (row == null) {
        issues.add(new Issue(Kind.CHECKPOINT_MISSING_IN_DATABASE, null, 0, id));
      } else if (!worm.matches(row, id, versions.getFirst())) {
        fail(failuresById, id, Kind.CHECKPOINT_DIFFERS_FROM_WORM);
      }
    }
    for (Checkpoint row : checkpoints) {
      if (!wormIds.contains(row.id())) {
        fail(failuresById, row.id(), Kind.CHECKPOINT_MISSING_IN_WORM);
      }
    }
    failuresById.forEach(
        (id, kinds) -> kinds.forEach(kind -> issues.add(new Issue(kind, null, 0, id))));
    return check(eventsByScope, checkpoints, issues, failuresById, VerificationReport.Mode.FULL);
  }

  private static void fail(Map<Long, List<Kind>> failuresById, long id, Kind kind) {
    failuresById.computeIfAbsent(id, key -> new ArrayList<>()).add(kind);
  }

  private VerificationReport check(
      Map<String, List<AuditEvent>> eventsByScope,
      List<Checkpoint> checkpoints,
      List<Issue> checkpointIssues,
      Map<Long, List<Kind>> failuresById,
      VerificationReport.Mode mode) {
    List<Gap> gaps = new ArrayList<>();
    long expectedId = 1;
    @Nullable Checkpoint previous = null;
    @Nullable Instant previousGenTime = null;
    for (Checkpoint checkpoint : checkpoints) {
      boolean contiguous = checkpoint.id() == expectedId;
      if (!contiguous) {
        checkpointIssues.add(new Issue(Kind.CHECKPOINT_MISSING, null, 0, expectedId));
      }
      expectedId = checkpoint.id() + 1;
      List<Kind> failures = new ArrayList<>();
      Instant genTime = checkCheckpoint(checkpoint, failures);
      if (contiguous && !linksTo(checkpoint, previous)) {
        failures.add(Kind.PREVIOUS_CHECKPOINT_MISMATCH);
      }
      // genTime crescente com o id; intervalo longo entre consecutivos vira lacuna
      if (previous != null && previousGenTime != null && genTime != null) {
        if (genTime.isBefore(previousGenTime)) {
          failures.add(Kind.GEN_TIME_OUT_OF_ORDER);
        } else {
          Duration interval = Duration.between(previousGenTime, genTime);
          if (interval.compareTo(options.maxInterval()) > 0) {
            gaps.add(new Gap(previous.id(), checkpoint.id(), interval));
          }
        }
      }
      previous = checkpoint;
      previousGenTime = genTime;
      failures.forEach(kind -> checkpointIssues.add(new Issue(kind, null, 0, checkpoint.id())));
      failuresById.computeIfAbsent(checkpoint.id(), key -> new ArrayList<>()).addAll(failures);
    }

    Map<String, ScopeReport> scopes = new LinkedHashMap<>();
    eventsByScope.forEach((scope, events) ->
        scopes.put(scope, verifyScope(scope, events, checkpoints, failuresById)));
    return new VerificationReport(mode, checkpointIssues, scopes, gaps);
  }

  /** O encadeamento: o primeiro não tem anterior; os demais apontam o hash do anterior. */
  private static boolean linksTo(Checkpoint checkpoint, @Nullable Checkpoint previous) {
    if (previous == null) {
      return checkpoint.prevCheckpointHash() == null;
    }
    return previous.recomputeHash().equals(checkpoint.prevCheckpointHash());
  }

  /** Confere o checkpoint e devolve o {@code genTime} lido do carimbo, quando legível. */
  private @Nullable Instant checkCheckpoint(Checkpoint checkpoint, List<Kind> failures) {
    String recomputedHash = checkpoint.recomputeHash();
    if (!recomputedHash.equals(checkpoint.checkpointHash())) {
      failures.add(Kind.CHECKPOINT_HASH_MISMATCH);
    }
    List<Checkpoint.StoredLeaf> leaves = checkpoint.leaves();
    boolean leafSetValid = leaves.size() == checkpoint.leafCount();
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

    // O carimbo vale para o cabeçalho recalculado, e não para o hash gravado na linha
    TimestampCheck stamp =
        timestampValidator.check(checkpoint.tsaToken(), HexFormat.of().parseHex(recomputedHash));
    if (!stamp.valid()) {
      failures.add(Kind.TIMESTAMP_INVALID);
    }
    Instant genTime = stamp.genTime();
    if (genTime != null) {
      // Distância absoluta, como na parte 1: o genTime pode sair truncado no segundo e o relógio
      // da TSA pode estar atrás do relógio do job
      boolean inWindow =
          Duration.between(checkpoint.createdAt(), genTime).abs().compareTo(options.maxStampDelay())
              <= 0;
      if (!inWindow || !genTime.equals(checkpoint.tsaGenTime())) {
        failures.add(Kind.STAMP_TIME_MISMATCH);
      }
    }
    return genTime;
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
