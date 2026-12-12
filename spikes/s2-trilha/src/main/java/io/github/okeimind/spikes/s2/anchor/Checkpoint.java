package io.github.okeimind.spikes.s2.anchor;

import io.github.okeimind.spikes.s2.jcs.Jcs;
import io.github.okeimind.spikes.s2.trail.Sha256;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Checkpoint gravado: o cabeçalho encadeado, o carimbo do cabeçalho e as folhas com as provas.
 *
 * <p>Cabeçalho: {@code {"created_at", "id", "leaf_count", "merkle_root", "prev_checkpoint_hash"}}.
 * {@code checkpoint_hash = SHA-256(JCS(cabeçalho))}, e o carimbo é pedido sobre esses 32 bytes.
 * {@code prev_checkpoint_hash} é o {@code checkpoint_hash} do checkpoint anterior, nulo só no
 * primeiro. {@code created_at} entra no cabeçalho como texto ISO-8601 em UTC ({@link
 * Instant#toString}), com até microssegundos.
 *
 * @param createdAt instante do checkpoint, do relógio injetado no checkpointer
 * @param checkpointHash o {@code checkpoint_hash} gravado; o verificador recalcula o do cabeçalho
 * @param tsaGenTime {@code genTime} do carimbo, copiado na gravação; o verificador lê o do token
 * @param wormKey chave do objeto na WORM; nula só nos checkpoints gravados sem a WORM
 * @param wormVersionId versão do objeto na WORM gravada com a linha; nula como {@code wormKey}
 */
public record Checkpoint(
    long id,
    Instant createdAt,
    @Nullable String prevCheckpointHash,
    String merkleRoot,
    int leafCount,
    String checkpointHash,
    byte[] tsaToken,
    Instant tsaGenTime,
    List<StoredLeaf> leaves,
    @Nullable String wormKey,
    @Nullable String wormVersionId) {

  public Checkpoint {
    Objects.requireNonNull(createdAt, "createdAt");
    Objects.requireNonNull(merkleRoot, "merkleRoot");
    Objects.requireNonNull(checkpointHash, "checkpointHash");
    Objects.requireNonNull(tsaToken, "tsaToken");
    Objects.requireNonNull(tsaGenTime, "tsaGenTime");
    leaves = List.copyOf(leaves);
  }

  /** Cabeçalho com os valores dados, na forma que entra na JCS. */
  public static Map<String, @Nullable Object> header(
      long id,
      Instant createdAt,
      @Nullable String prevCheckpointHash,
      String merkleRoot,
      int leafCount) {
    Map<String, @Nullable Object> header = new LinkedHashMap<>();
    header.put("created_at", createdAt.toString());
    header.put("id", id);
    header.put("leaf_count", leafCount);
    header.put("merkle_root", merkleRoot);
    header.put("prev_checkpoint_hash", prevCheckpointHash);
    return header;
  }

  /** {@code SHA-256(JCS(cabeçalho))} em hexadecimal. */
  public static String hashOf(Map<String, @Nullable Object> header) {
    return Sha256.hex(Jcs.canonicalize(header));
  }

  public Map<String, @Nullable Object> header() {
    return header(id, createdAt, prevCheckpointHash, merkleRoot, leafCount);
  }

  /** O {@code checkpoint_hash} recalculado a partir do cabeçalho gravado. */
  public String recomputeHash() {
    return hashOf(header());
  }

  public byte[] rootBytes() {
    return HexFormat.of().parseHex(merkleRoot);
  }

  /** Os 32 bytes do {@code checkpoint_hash} gravado: os dados carimbados. */
  public byte[] checkpointHashBytes() {
    return HexFormat.of().parseHex(checkpointHash);
  }

  /**
   * Folha gravada, com a prova de inclusão até a raiz.
   *
   * @param proof hashes irmãos em hexadecimal, da folha para a raiz
   */
  public record StoredLeaf(int index, AnchorLeaf leaf, List<String> proof) {

    public StoredLeaf {
      Objects.requireNonNull(leaf, "leaf");
      proof = List.copyOf(proof);
    }

    public List<byte[]> proofBytes() {
      return proof.stream().map(HexFormat.of()::parseHex).toList();
    }
  }
}
