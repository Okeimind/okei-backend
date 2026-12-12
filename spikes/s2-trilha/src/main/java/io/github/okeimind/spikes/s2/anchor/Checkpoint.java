package io.github.okeimind.spikes.s2.anchor;

import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;

/**
 * Checkpoint gravado: a raiz da árvore das cabeças, o carimbo da raiz e as folhas com as provas.
 *
 * @param createdAt instante do checkpoint, do relógio injetado no checkpointer
 * @param tsaGenTime {@code genTime} do carimbo, copiado na gravação; o verificador lê o do token
 */
public record Checkpoint(
    long id,
    Instant createdAt,
    String merkleRoot,
    byte[] tsaToken,
    Instant tsaGenTime,
    int leafCount,
    List<StoredLeaf> leaves) {

  public Checkpoint {
    Objects.requireNonNull(createdAt, "createdAt");
    Objects.requireNonNull(merkleRoot, "merkleRoot");
    Objects.requireNonNull(tsaToken, "tsaToken");
    Objects.requireNonNull(tsaGenTime, "tsaGenTime");
    leaves = List.copyOf(leaves);
  }

  public byte[] rootBytes() {
    return HexFormat.of().parseHex(merkleRoot);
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
