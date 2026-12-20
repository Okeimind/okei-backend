package io.github.okeimind.audit.verify;

import io.github.okeimind.audit.ActorType;
import io.github.okeimind.audit.AuditScope;
import io.github.okeimind.audit.internal.EventHash;
import io.github.okeimind.audit.internal.HashedEvent;
import io.github.okeimind.audit.verify.TrailSource.Event;
import io.github.okeimind.audit.verify.TrailSource.Head;
import io.github.okeimind.audit.verify.TrailSource.Leaf;
import io.github.okeimind.shared.Jcs;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * Percorre um escopo em páginas de eventos por {@code seq}, recalcula o hash de cada evento pelo
 * {@link EventHash} do {@code append} e, quando recebe os checkpoints, confere ao mesmo tempo as
 * folhas do escopo, também em páginas, contra a cabeça recalculada no {@code seq} de cada folha.
 * Guarda só a página corrente, a próxima folha e os números do resultado.
 */
final class ScopeWalker {

  /** Resultado do percurso, antes de virar {@link ScopeResult} ou {@link ChainResult}. */
  record Walk(
      AuditScope scope,
      long lastSeq,
      long anchoredSeq,
      long chainBrokenFrom,
      long anchorFailedThrough,
      List<Finding> findings,
      int omittedFindings,
      List<RetroactiveEvent> retroactive,
      long retroactiveCount,
      boolean complete) {

    ScopeResult toScopeResult() {
      return new ScopeResult(
          scope,
          lastSeq,
          anchoredSeq,
          chainBrokenFrom,
          anchorFailedThrough,
          findings,
          omittedFindings);
    }

    ChainResult toChainResult() {
      return new ChainResult(scope, lastSeq, chainBrokenFrom, findings, omittedFindings, complete);
    }
  }

  private final TrailSource source;
  private final VerifierOptions options;
  private final GenTimeRules rules;
  private final boolean compareAnchoredHeads;

  ScopeWalker(TrailSource source, VerifierOptions options, boolean compareAnchoredHeads) {
    this.source = Objects.requireNonNull(source, "source");
    this.options = Objects.requireNonNull(options, "options");
    this.rules = new GenTimeRules(options);
    this.compareAnchoredHeads = compareAnchoredHeads;
  }

  /**
   * Percorre o escopo.
   *
   * @param checkpoints estado dos checkpoints do ambiente; nulo na verificação só da cadeia, que
   *     não lê folha
   */
  Walk walk(
      String environment,
      AuditScope scope,
      CheckpointVerifier.@Nullable Outcome checkpoints,
      Deadline deadline) {
    Accumulator acc = new Accumulator(scope, options.maxListedFindings());
    Leaves leaves = new Leaves(environment, scope, checkpoints != null);
    long expectedSeq = 1;
    @Nullable String previousHash = null;
    long afterSeq = 0;
    boolean complete = true;
    pages:
    while (true) {
      if (deadline.expired()) {
        complete = false;
        break;
      }
      List<Event> page = source.events(environment, scope, afterSeq, options.pageSize());
      for (Event event : page) {
        long seq = event.seq();
        if (seq != expectedSeq) {
          acc.chain(Math.min(seq, expectedSeq), Reason.SEQ_GAP);
        }
        if (!Objects.equals(event.prevHash(), previousHash)) {
          acc.chain(seq, Reason.PREV_HASH_MISMATCH);
        }
        @Nullable String recomputed = recompute(environment, scope, event);
        if (recomputed == null || !recomputed.equals(event.hash())) {
          acc.chain(seq, Reason.HASH_MISMATCH);
        }
        String head = recomputed != null ? recomputed : event.hash();
        if (checkpoints != null) {
          // Folhas de seq anterior ao deste evento apontam evento que sumiu
          for (Leaf leaf = leaves.peek(); leaf != null && leaf.seq() < seq; leaf = leaves.peek()) {
            checkLeaf(environment, leaves.next(), null, checkpoints, acc);
          }
          Leaf covering = leaves.peek();
          if (covering != null) {
            retroactive(event, covering, checkpoints, acc);
          }
          for (Leaf leaf = leaves.peek(); leaf != null && leaf.seq() == seq; leaf = leaves.peek()) {
            checkLeaf(environment, leaves.next(), head, checkpoints, acc);
          }
        }
        previousHash = head;
        expectedSeq = seq + 1;
        acc.lastSeq = Math.max(acc.lastSeq, seq);
        afterSeq = seq;
      }
      if (page.size() < options.pageSize()) {
        break pages;
      }
    }
    if (complete && checkpoints != null) {
      for (Leaf leaf = leaves.next(); leaf != null; leaf = leaves.next()) {
        checkLeaf(environment, leaf, null, checkpoints, acc);
      }
    }
    if (complete) {
      checkHead(environment, scope, previousHash, acc);
    }
    return acc.toWalk(complete);
  }

  /** Cabeça gravada contra o último evento lido. */
  private void checkHead(
      String environment, AuditScope scope, @Nullable String lastHash, Accumulator acc) {
    Optional<Head> head = source.head(environment, scope);
    if (head.isEmpty()) {
      if (acc.lastSeq > 0) {
        acc.chain(acc.lastSeq, Reason.HEAD_MISMATCH);
      }
      return;
    }
    long headSeq = head.get().lastSeq();
    if (headSeq > acc.lastSeq) {
      acc.chain(acc.lastSeq + 1, Reason.SEQ_GAP);
    } else if (headSeq < acc.lastSeq || !Objects.equals(head.get().lastHash(), lastHash)) {
      acc.chain(Math.max(acc.lastSeq, 1), Reason.HEAD_MISMATCH);
    }
  }

  /**
   * Confere a folha: o checkpoint dela confere, a prova leva à raiz gravada e a cabeça recalculada
   * no {@code seq} da folha é o hash da folha.
   *
   * @param head hash recalculado do evento no {@code seq} da folha; nulo quando ele não existe
   */
  private void checkLeaf(
      String environment,
      Leaf leaf,
      @Nullable String head,
      CheckpointVerifier.Outcome checkpoints,
      Accumulator acc) {
    List<Reason> reasons = new ArrayList<>();
    CheckpointVerifier.State state = checkpoints.states().get(leaf.checkpointId());
    if (state == null) {
      reasons.add(Reason.CHECKPOINT_MISSING);
    } else {
      reasons.addAll(state.reasons());
      byte[] leafHash = new AnchorLeaf(leaf.scope(), leaf.seq(), leaf.headHash()).hash();
      if (!Merkle.verifyInclusion(
          leafHash, leaf.index(), state.leafCount(), proofBytes(leaf.proof()), state.root())) {
        reasons.add(Reason.INCLUSION_PROOF_INVALID);
      }
    }
    if (compareAnchoredHeads) {
      Reason headReason = null;
      if (head == null) {
        headReason = Reason.ANCHORED_EVENT_MISSING;
      } else if (!head.equals(leaf.headHash())) {
        headReason = Reason.ANCHORED_HEAD_MISMATCH;
      }
      if (headReason != null) {
        String other = otherEnvironment(environment);
        if (leaf.headHash().equals(source.eventHash(other, leaf.scope(), leaf.seq()))) {
          headReason = Reason.LEAF_FROM_OTHER_ENVIRONMENT;
        }
        reasons.add(headReason);
      }
    }
    if (reasons.isEmpty()) {
      acc.anchoredSeq = Math.max(acc.anchoredSeq, leaf.seq());
    } else {
      acc.anchorFailedThrough = Math.max(acc.anchorFailedThrough, leaf.seq());
      for (Reason reason : reasons) {
        acc.finding(new Finding(leaf.seq(), leaf.checkpointId(), reason));
      }
    }
  }

  /** Sinal de evento retroativo, fora de uma lacuna. */
  private void retroactive(
      Event event, Leaf covering, CheckpointVerifier.Outcome checkpoints, Accumulator acc) {
    CheckpointVerifier.State state = checkpoints.states().get(covering.checkpointId());
    if (state == null || state.genTime() == null || state.afterGap()) {
      return;
    }
    Instant genTime = state.genTime();
    if (rules.retroactive(event.occurredAt(), genTime)) {
      acc.retroactiveCount++;
      if (acc.retroactive.size() < options.maxListedFindings()) {
        acc.retroactive.add(
            new RetroactiveEvent(
                acc.scope,
                event.seq(),
                covering.checkpointId(),
                java.time.Duration.between(event.occurredAt(), genTime)));
      }
    }
  }

  /**
   * Hash recalculado a partir da linha, pelo mesmo cálculo do {@code append}. Nulo quando a linha
   * não poderia ter sido gravada pelo {@code append}: tipo de ator desconhecido, instante fora do
   * milissegundo, {@code prev_hash} incoerente com o {@code seq}, payload que não é objeto.
   */
  @SuppressWarnings("unchecked")
  private static @Nullable String recompute(String environment, AuditScope scope, Event event) {
    try {
      ActorType actorType = actorType(event.actorType());
      Object data = Jcs.parse(event.payload());
      if (actorType == null || !(data instanceof Map<?, ?>)) {
        return null;
      }
      return EventHash.of(
          new HashedEvent(
              event.organizationId(),
              event.accountId(),
              environment,
              scope,
              event.seq(),
              event.prevHash(),
              event.type(),
              event.occurredAt(),
              actorType,
              event.actorId(),
              event.onBehalfOf(),
              (Map<String, @Nullable Object>) data));
    } catch (RuntimeException e) {
      // Sem a mensagem: ela pode citar parte do payload
      return null;
    }
  }

  private static @Nullable ActorType actorType(String value) {
    for (ActorType type : ActorType.values()) {
      if (type.value().equals(value)) {
        return type;
      }
    }
    return null;
  }

  private static List<byte[]> proofBytes(List<String> proof) {
    List<byte[]> bytes = new ArrayList<>(proof.size());
    for (String node : proof) {
      try {
        bytes.add(HexFormat.of().parseHex(node));
      } catch (IllegalArgumentException e) {
        bytes.add(new byte[0]);
      }
    }
    return bytes;
  }

  static String otherEnvironment(String environment) {
    return environment.equals("production") ? "sandbox" : "production";
  }

  /** Folhas do escopo lidas em páginas, com uma de antecedência. */
  private final class Leaves {

    private final String environment;
    private final AuditScope scope;
    private final Deque<Leaf> buffer = new ArrayDeque<>();
    private @Nullable Leaf last;
    private boolean exhausted;

    Leaves(String environment, AuditScope scope, boolean enabled) {
      this.environment = environment;
      this.scope = scope;
      this.exhausted = !enabled;
    }

    @Nullable Leaf peek() {
      fill();
      return buffer.peekFirst();
    }

    @Nullable Leaf next() {
      fill();
      return buffer.pollFirst();
    }

    private void fill() {
      if (!buffer.isEmpty() || exhausted) {
        return;
      }
      List<Leaf> page = source.scopeLeaves(environment, scope, last, options.pageSize());
      buffer.addAll(page);
      if (!page.isEmpty()) {
        last = page.getLast();
      }
      if (page.size() < options.pageSize()) {
        exhausted = true;
      }
    }
  }

  /** Números do escopo e achados até o teto. */
  private static final class Accumulator {

    private final AuditScope scope;
    private final int max;
    private final List<Finding> findings = new ArrayList<>();
    private final List<RetroactiveEvent> retroactive = new ArrayList<>();
    private int omitted;
    private long lastSeq;
    private long anchoredSeq;
    private long chainBrokenFrom;
    private long anchorFailedThrough;
    private long retroactiveCount;

    Accumulator(AuditScope scope, int max) {
      this.scope = scope;
      this.max = max;
    }

    void chain(long seq, Reason reason) {
      chainBrokenFrom = chainBrokenFrom == 0 ? seq : Math.min(chainBrokenFrom, seq);
      finding(new Finding(seq, 0, reason));
    }

    void finding(Finding finding) {
      if (findings.size() < max) {
        findings.add(finding);
      } else {
        omitted++;
      }
    }

    Walk toWalk(boolean complete) {
      return new Walk(
          scope,
          lastSeq,
          anchoredSeq,
          chainBrokenFrom,
          anchorFailedThrough,
          findings,
          omitted,
          retroactive,
          retroactiveCount,
          complete);
    }
  }
}
