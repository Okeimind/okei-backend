package io.github.okeimind.audit.verify;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/**
 * O que a verificação completa achou fora do banco, por id de checkpoint do ambiente: a comparação
 * com a WORM e a conferência do carimbo guardado contra as âncoras. O verificador junta esses
 * motivos aos do checkpoint do banco de mesmo id, e o checkpoint com algum deles deixa de conferir
 * para os escopos; o id sem linha no banco sai como achado próprio.
 *
 * <p>Monta-se fora do pacote: o verificador não alcança a WORM nem o adaptador da TSA.
 */
public final class CheckpointEvidence {

  private final Map<Long, List<Reason>> reasons = new TreeMap<>();

  /** Acrescenta o motivo ao id, sem repetir. */
  public CheckpointEvidence add(long checkpointId, Reason reason) {
    Objects.requireNonNull(reason, "reason");
    if (checkpointId < 1) {
      throw new IllegalArgumentException("checkpoint ids start at 1");
    }
    List<Reason> list = reasons.computeIfAbsent(checkpointId, id -> new ArrayList<>());
    if (!list.contains(reason)) {
      list.add(reason);
    }
    return this;
  }

  /** Motivos do id, na ordem em que foram acrescentados; vazia sem achado. */
  public List<Reason> reasons(long checkpointId) {
    return List.copyOf(reasons.getOrDefault(checkpointId, List.of()));
  }

  /** Ids com algum motivo, em ordem crescente. */
  List<Long> ids() {
    return List.copyOf(reasons.keySet());
  }

  public boolean isEmpty() {
    return reasons.isEmpty();
  }
}
