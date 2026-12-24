package io.github.okeimind.audit.anchor;

import io.github.okeimind.audit.verify.AnchorLeaf;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * {@link AnchorStore} em memória dos testes de unidade: checkpoints e paradas por ambiente, as
 * cabeças que avançaram e os hashes dos eventos, postos pelo teste.
 */
final class InMemoryAnchorStore implements AnchorStore {

  final Map<String, TreeMap<Long, StoredCheckpoint>> checkpoints = new HashMap<>();
  final Map<String, List<Halt>> halts = new HashMap<>();
  final Map<String, List<AnchorLeaf>> heads = new HashMap<>();
  final Map<String, Map<String, String>> eventHashes = new HashMap<>();

  private TreeMap<Long, StoredCheckpoint> of(String environment) {
    return checkpoints.computeIfAbsent(environment, e -> new TreeMap<>());
  }

  /** Cabeças que avançaram no ambiente, como a {@code list_advanced_heads} devolveria. */
  void heads(String environment, List<AnchorLeaf> advanced) {
    heads.put(environment, List.copyOf(advanced));
  }

  /** Hash gravado do evento do escopo no seq. */
  void eventHash(String environment, AnchorLeaf at, String hash) {
    eventHashes
        .computeIfAbsent(environment, e -> new HashMap<>())
        .put(at.scope().opaque() + "#" + at.seq(), hash);
  }

  @Override
  public synchronized State read(String environment) {
    TreeMap<Long, StoredCheckpoint> stored = of(environment);
    return new State(
        halts.getOrDefault(environment, List.of()),
        stored.isEmpty() ? Optional.empty() : Optional.of(stored.lastEntry().getValue()));
  }

  @Override
  public synchronized List<Long> checkpointIdsAfter(String environment, long afterId) {
    return List.copyOf(of(environment).tailMap(afterId, false).keySet());
  }

  @Override
  public synchronized Optional<StoredCheckpoint> checkpoint(String environment, long id) {
    return Optional.ofNullable(of(environment).get(id));
  }

  @Override
  public synchronized List<AnchorLeaf> advancedHeads(String environment) {
    List<AnchorLeaf> advanced = new ArrayList<>();
    for (AnchorLeaf head : heads.getOrDefault(environment, List.of())) {
      boolean anchored =
          of(environment).values().stream()
              .flatMap(checkpoint -> checkpoint.leaves().stream())
              .anyMatch(leaf ->
                  leaf.leaf().scope().equals(head.scope()) && leaf.leaf().seq() == head.seq());
      if (!anchored) {
        advanced.add(head);
      }
    }
    return advanced;
  }

  @Override
  public synchronized List<@Nullable String> eventHashes(
      String environment, List<AnchorLeaf> leaves) {
    List<@Nullable String> hashes = new ArrayList<>();
    Map<String, String> known = eventHashes.getOrDefault(environment, Map.of());
    for (AnchorLeaf leaf : leaves) {
      hashes.add(known.get(leaf.scope().opaque() + "#" + leaf.seq()));
    }
    return hashes;
  }

  @Override
  public synchronized void insert(String environment, StoredCheckpoint checkpoint) {
    if (of(environment).putIfAbsent(checkpoint.id(), checkpoint) != null) {
      throw new IllegalStateException("duplicate checkpoint id");
    }
  }

  @Override
  public synchronized boolean restore(
      String environment, StoredCheckpoint checkpoint, Instant haltedAt) {
    insert(environment, checkpoint);
    List<AnchorLeaf> leaves =
        checkpoint.leaves().stream().map(StoredCheckpoint.StoredLeaf::leaf).toList();
    List<@Nullable String> hashes = eventHashes(environment, leaves);
    for (int i = 0; i < leaves.size(); i++) {
      if (!leaves.get(i).headHash().equals(hashes.get(i))) {
        halt(environment, HaltReason.RESTORED_LEAF_MISMATCH, checkpoint.id(), haltedAt);
        return false;
      }
    }
    return true;
  }

  @Override
  public synchronized void halt(
      String environment, HaltReason reason, long checkpointId, Instant haltedAt) {
    halts
        .computeIfAbsent(environment, e -> new ArrayList<>())
        .add(new Halt(UUID.randomUUID(), reason, checkpointId, haltedAt));
  }

  @Override
  public synchronized void haltUnlessPending(
      String environment, HaltReason reason, long checkpointId, Instant haltedAt) {
    boolean pending =
        halts.getOrDefault(environment, List.of()).stream()
            .anyMatch(halt -> halt.reason() == reason && halt.checkpointId() == checkpointId);
    if (!pending) {
      halt(environment, reason, checkpointId, haltedAt);
    }
  }

  /** Reconhecimento de todas as paradas do ambiente. */
  synchronized void acknowledge(String environment) {
    halts.remove(environment);
  }
}
