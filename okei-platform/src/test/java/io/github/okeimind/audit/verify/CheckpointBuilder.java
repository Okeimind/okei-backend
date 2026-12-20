package io.github.okeimind.audit.verify;

import io.github.okeimind.audit.verify.TrailSource.Checkpoint;
import io.github.okeimind.audit.verify.TrailSource.Leaf;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * Montador de checkpoint dos testes, no lugar do job: ordena as folhas por escopo, monta a raiz e
 * as provas com o lado de montar do {@link Merkle}, encadeia o cabeçalho e carimba o {@code
 * checkpoint_hash} na {@code DevTsa}.
 */
public final class CheckpointBuilder {

  /** Checkpoint montado, pronto para gravar. */
  public record Built(Checkpoint row, List<Leaf> leaves) {}

  private CheckpointBuilder() {}

  /**
   * @param createdAt instante do checkpoint, truncado em microssegundos
   * @param stampAt relógio da TSA no momento do carimbo
   */
  public static Built build(
      TestStamps stamps,
      String environment,
      long id,
      Instant createdAt,
      Instant stampAt,
      @Nullable String prevCheckpointHash,
      List<AnchorLeaf> heads) {
    List<AnchorLeaf> sorted = AnchorLeaf.sorted(heads);
    List<byte[]> hashes = sorted.stream().map(AnchorLeaf::hash).toList();
    String root = HexFormat.of().formatHex(Merkle.root(hashes));
    Instant at = createdAt.truncatedTo(ChronoUnit.MICROS);
    CheckpointHeader header =
        new CheckpointHeader(environment, id, at, sorted.size(), root, prevCheckpointHash);
    String hash = header.hash();
    byte[] token = stamps.stamp(hash, stampAt);
    List<Leaf> leaves = new ArrayList<>();
    for (int i = 0; i < sorted.size(); i++) {
      AnchorLeaf leaf = sorted.get(i);
      List<String> proof =
          Merkle.inclusionProof(hashes, i).stream().map(HexFormat.of()::formatHex).toList();
      leaves.add(new Leaf(id, i, leaf.scope(), leaf.seq(), leaf.headHash(), proof));
    }
    Checkpoint row =
        new Checkpoint(
            id,
            at,
            sorted.size(),
            root,
            prevCheckpointHash,
            hash,
            token,
            TestStamps.genTimeOf(token));
    return new Built(row, leaves);
  }
}
