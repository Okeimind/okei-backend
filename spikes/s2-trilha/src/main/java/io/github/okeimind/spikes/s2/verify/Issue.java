package io.github.okeimind.spikes.s2.verify;

import org.jspecify.annotations.Nullable;

/**
 * Problema encontrado na verificação.
 *
 * @param scope escopo afetado; {@code null} nos problemas do checkpoint como um todo
 * @param seq evento afetado: na cadeia, o primeiro evento inválido; na âncora, o {@code seq}
 *     ancorado pela folha; {@code 0} quando não se aplica
 * @param checkpointId checkpoint envolvido; {@code 0} quando não se aplica
 */
public record Issue(Kind kind, @Nullable String scope, long seq, long checkpointId) {

  public enum Kind {
    // Cadeia, recalculada a partir dos eventos gravados
    SCOPE_MISMATCH(true),
    SEQ_GAP(true),
    BROKEN_LINK(true),
    HASH_MISMATCH(true),
    // Âncora
    CHECKPOINT_MISSING(false),
    CHECKPOINT_HASH_MISMATCH(false),
    PREVIOUS_CHECKPOINT_MISMATCH(false),
    LEAF_SET_INVALID(false),
    ROOT_MISMATCH(false),
    TIMESTAMP_INVALID(false),
    STAMP_TIME_MISMATCH(false),
    INCLUSION_PROOF_INVALID(false),
    ANCHORED_EVENT_MISSING(false),
    ANCHORED_HEAD_MISMATCH(false);

    private final boolean chain;

    Kind(boolean chain) {
      this.chain = chain;
    }

    /** Problema da cadeia (vale do {@code seq} em diante) ou da âncora (vale até o {@code seq}). */
    public boolean isChain() {
      return chain;
    }
  }
}
