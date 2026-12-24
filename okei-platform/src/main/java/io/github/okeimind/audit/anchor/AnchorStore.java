package io.github.okeimind.audit.anchor;

import io.github.okeimind.audit.verify.AnchorLeaf;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * O que o job lê e grava no banco, sempre por ambiente. Cada método roda na própria transação curta
 * e devolve a conexão antes de voltar: nenhuma transação nem conexão fica com o job durante o
 * carimbo ou a escrita na WORM.
 */
interface AnchorStore {

  /** Parada sem reconhecimento. */
  record Halt(UUID id, HaltReason reason, long checkpointId, Instant haltedAt) {}

  /** Paradas sem reconhecimento e o último checkpoint do ambiente, lidos no mesmo instantâneo. */
  record State(List<Halt> halts, Optional<StoredCheckpoint> last) {

    public State {
      halts = List.copyOf(halts);
    }
  }

  State read(String environment);

  /** Ids dos checkpoints do ambiente maiores que {@code afterId}, em ordem crescente. */
  List<Long> checkpointIdsAfter(String environment, long afterId);

  /** O checkpoint gravado com o id, com as folhas. */
  Optional<StoredCheckpoint> checkpoint(String environment, long id);

  /**
   * Cabeças do ambiente que nenhum checkpoint do ambiente ancorou ({@code list_advanced_heads}).
   */
  List<AnchorLeaf> advancedHeads(String environment);

  /**
   * Hash gravado do evento no {@code seq} de cada folha, na ordem das folhas, ou nulo quando não há
   * evento ({@code event_hash_at}, em lotes).
   */
  List<@Nullable String> eventHashes(String environment, List<AnchorLeaf> leaves);

  /** Grava a linha e as folhas do checkpoint. */
  void insert(String environment, StoredCheckpoint checkpoint);

  /**
   * Regrava a linha e as folhas do checkpoint lido da WORM e confere cada folha contra o hash
   * gravado do evento, na mesma transação. Se alguma folha não confere, grava também a parada com
   * {@link HaltReason#RESTORED_LEAF_MISMATCH} no instante dado, antes do mesmo {@code COMMIT}.
   *
   * @return {@code true} se todas as folhas conferem
   */
  boolean restore(String environment, StoredCheckpoint checkpoint, Instant haltedAt);

  /** Grava a parada. */
  void halt(String environment, HaltReason reason, long checkpointId, Instant haltedAt);

  /**
   * Grava a parada se o ambiente não tiver outra sem reconhecimento com o mesmo motivo e o mesmo id
   * de checkpoint.
   */
  void haltUnlessPending(
      String environment, HaltReason reason, long checkpointId, Instant haltedAt);
}
