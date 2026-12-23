package io.github.okeimind.audit.anchor;

import io.github.okeimind.audit.verify.AnchorLeaf;
import io.github.okeimind.audit.verify.CheckpointHeader;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/**
 * Checkpoint como fica gravado: o cabeçalho, o {@code checkpoint_hash}, o carimbo, as folhas com a
 * prova de inclusão e a chave e a versão do objeto na WORM.
 *
 * @param tsaToken {@code TimeStampToken} em DER
 * @param tsaGenTime {@code genTime} do carimbo
 */
public record StoredCheckpoint(
    CheckpointHeader header,
    String checkpointHash,
    byte[] tsaToken,
    Instant tsaGenTime,
    List<StoredLeaf> leaves,
    String wormKey,
    String wormVersionId) {

  /**
   * Folha gravada.
   *
   * @param index posição da folha na árvore
   * @param proof hashes irmãos em hexadecimal, da folha para a raiz
   */
  public record StoredLeaf(int index, AnchorLeaf leaf, List<String> proof) {

    public StoredLeaf {
      Objects.requireNonNull(leaf, "leaf");
      proof = List.copyOf(proof);
    }
  }

  public StoredCheckpoint {
    Objects.requireNonNull(header, "header");
    Objects.requireNonNull(checkpointHash, "checkpointHash");
    tsaToken = Objects.requireNonNull(tsaToken, "tsaToken").clone();
    Objects.requireNonNull(tsaGenTime, "tsaGenTime");
    leaves = List.copyOf(leaves);
    Objects.requireNonNull(wormKey, "wormKey");
    Objects.requireNonNull(wormVersionId, "wormVersionId");
  }

  public long id() {
    return header.id();
  }

  @Override
  public byte[] tsaToken() {
    return tsaToken.clone();
  }

  StoredCheckpoint withWorm(String key, String versionId) {
    return new StoredCheckpoint(
        header, checkpointHash, tsaToken, tsaGenTime, leaves, key, versionId);
  }

  @Override
  public boolean equals(Object other) {
    return other instanceof StoredCheckpoint that
        && header.equals(that.header)
        && checkpointHash.equals(that.checkpointHash)
        && Arrays.equals(tsaToken, that.tsaToken)
        && tsaGenTime.equals(that.tsaGenTime)
        && leaves.equals(that.leaves)
        && wormKey.equals(that.wormKey)
        && wormVersionId.equals(that.wormVersionId);
  }

  @Override
  public int hashCode() {
    return Objects.hash(header, checkpointHash);
  }

  /** Só o ambiente, o id e a contagem de folhas: sem carimbo, escopos nem chave. */
  @Override
  public String toString() {
    return "StoredCheckpoint[environment="
        + header.environment()
        + ", id="
        + header.id()
        + ", leaves="
        + leaves.size()
        + "]";
  }
}
