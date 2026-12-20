package io.github.okeimind.audit.verify;

/**
 * Motivos de reprovação, conjunto fechado. Os da cadeia valem do {@code seq} apontado em diante; os
 * da âncora valem até o {@code seq} da folha, porque a folha ancora a cadeia inteira até ela.
 */
public enum Reason {

  // Cadeia de eventos, recalculada a partir das linhas gravadas

  /** {@code seq} fora da sequência contígua a partir de 1, ou cabeça adiante do último evento. */
  SEQ_GAP(Kind.CHAIN),
  /** {@code prev_hash} diferente do hash recalculado do evento anterior (nulo só no primeiro). */
  PREV_HASH_MISMATCH(Kind.CHAIN),
  /** Hash gravado diferente do recalculado, ou linha que o {@code append} nunca gravaria. */
  HASH_MISMATCH(Kind.CHAIN),
  /** Cabeça ({@code last_seq} e {@code last_hash}) diferente do último evento. */
  HEAD_MISMATCH(Kind.CHAIN),

  // Checkpoint, conferido por ambiente

  /** Falta o checkpoint com este id na sequência contígua do ambiente. */
  CHECKPOINT_MISSING(Kind.CHECKPOINT),
  /** {@code checkpoint_hash} gravado diferente do recalculado do cabeçalho. */
  CHECKPOINT_HASH_MISMATCH(Kind.CHECKPOINT),
  /** {@code prev_checkpoint_hash} diferente do hash recalculado do anterior do mesmo ambiente. */
  PREV_CHECKPOINT_MISMATCH(Kind.CHECKPOINT),
  /** Contagem de folhas diferente de {@code leaf_count}, ou índices fora de 0 a n-1 sem repetir. */
  LEAF_SET_INVALID(Kind.CHECKPOINT),
  /** Raiz recalculada com todas as folhas diferente da gravada. */
  ROOT_MISMATCH(Kind.CHECKPOINT),
  /** Bytes que não são um carimbo legível com resumo SHA-256. */
  STAMP_INVALID(Kind.CHECKPOINT),
  /** O resumo carimbado não é o do {@code checkpoint_hash} recalculado. */
  STAMP_DIGEST_MISMATCH(Kind.CHECKPOINT),
  /**
   * {@code tsa_gen_time} diferente do {@code genTime} do token, ou {@code genTime} a mais de {@code
   * maxStampDelay} do {@code created_at}, para antes ou para depois.
   */
  STAMP_TIME_MISMATCH(Kind.CHECKPOINT),
  /** {@code genTime} anterior ao do checkpoint de id menor. */
  GEN_TIME_OUT_OF_ORDER(Kind.CHECKPOINT),

  // Folha de um escopo, conferida contra a cadeia recalculada

  /** A prova de inclusão da folha não leva à raiz gravada. */
  INCLUSION_PROOF_INVALID(Kind.ANCHOR),
  /** A folha ancora um {@code seq} que não existe mais na cadeia do escopo. */
  ANCHORED_EVENT_MISSING(Kind.ANCHOR),
  /** A cabeça recalculada do escopo no {@code seq} da folha difere do hash da folha. */
  ANCHORED_HEAD_MISMATCH(Kind.ANCHOR),
  /** A folha carrega a cabeça do escopo no outro ambiente. */
  LEAF_FROM_OTHER_ENVIRONMENT(Kind.ANCHOR);

  /** Onde o motivo se aplica. */
  public enum Kind {
    /** Cadeia de um escopo, do {@code seq} em diante. */
    CHAIN,
    /** Checkpoint inteiro: todo evento coberto por ele fica reprovado. */
    CHECKPOINT,
    /** Folha de um escopo: os eventos até o {@code seq} da folha ficam reprovados. */
    ANCHOR
  }

  private final Kind kind;

  Reason(Kind kind) {
    this.kind = kind;
  }

  public Kind kind() {
    return kind;
  }
}
