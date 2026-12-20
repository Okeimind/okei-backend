package io.github.okeimind.audit.verify;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.audit.AuditScope;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * Árvore de Merkle da RFC 9162: vetores publicados do Certificate Transparency, provas de inclusão
 * de árvores de 1 a 33 folhas, recusas, prefixos distintos de folha e nó, nó ímpar sem duplicação,
 * dados da folha e cabeçalho do checkpoint.
 */
class MerkleTest {

  private static final HexFormat HEX = HexFormat.of();

  /** Folhas de teste do Certificate Transparency, em hexadecimal. */
  private static final List<String> CT_LEAVES =
      List.of(
          "",
          "00",
          "10",
          "2021",
          "3031",
          "40414243",
          "5051525354555657",
          "606162636465666768696a6b6c6d6e6f");

  private static List<byte[]> ctLeafHashes(int size) {
    return CT_LEAVES.subList(0, size).stream().map(h -> Merkle.leafHash(HEX.parseHex(h))).toList();
  }

  @ParameterizedTest(name = "{0} folhas")
  @CsvSource({
    "1, 6e340b9cffb37a989ca544e6bb780a2c78901d3fb33738768511a30617afa01d",
    "2, fac54203e7cc696cf0dfcb42c92a1d9dbaf70ad9e621f4bd8d98662f00e3c125",
    "3, aeb6bcfe274b70a14fb067a5e5578264db0fa9b51af5e0ba159158f329e06e77",
    "4, d37ee418976dd95753c1c73862b9398fa2a2cf9b4ff0fdfe8b30cd95209614b7",
    "5, 4e3bbb1f7b478dcfe71fb631631519a3bca12c9aefca1612bfce4c13a86264d4",
    "6, 76e67dadbcdf1e10e1b74ddc608abd2f98dfb16fbce75277b5232a127f2087ef",
    "7, ddb89be403809e325750d3d263cd78929c2942b7942a34b77e122c9594a74c8c",
    "8, 5dc9da79a70659a9ad559cb701ded9a2ab9d823aad2f4960cfe370eff4604328",
  })
  void rootMatchesTheCertificateTransparencyVectors(int size, String expectedRoot) {
    assertThat(HEX.formatHex(Merkle.root(ctLeafHashes(size)))).isEqualTo(expectedRoot);
  }

  @Test
  void everyInclusionProofVerifiesForTreesFromOneTo33Leaves() {
    for (int size = 1; size <= 33; size++) {
      List<byte[]> leaves = new ArrayList<>();
      for (int i = 0; i < size; i++) {
        leaves.add(Merkle.leafHash(("folha " + i).getBytes(StandardCharsets.UTF_8)));
      }
      byte[] root = Merkle.root(leaves);
      for (int index = 0; index < size; index++) {
        List<byte[]> proof = Merkle.inclusionProof(leaves, index);
        assertThat(Merkle.verifyInclusion(leaves.get(index), index, size, proof, root))
            .as("leaf %d of %d", index, size)
            .isTrue();
      }
    }
  }

  @Test
  void swappedIndexTruncatedProofAndFlippedBitAreRefused() {
    List<byte[]> leaves = ctLeafHashes(7);
    byte[] root = Merkle.root(leaves);
    List<byte[]> proof = Merkle.inclusionProof(leaves, 4);
    assertThat(Merkle.verifyInclusion(leaves.get(4), 4, 7, proof, root)).isTrue();

    assertThat(Merkle.verifyInclusion(leaves.get(4), 5, 7, proof, root)).isFalse();
    assertThat(Merkle.verifyInclusion(leaves.get(5), 4, 7, proof, root)).isFalse();
    assertThat(Merkle.verifyInclusion(leaves.get(4), 4, 7, proof.subList(1, proof.size()), root))
        .isFalse();
    List<byte[]> longer = new ArrayList<>(proof);
    longer.add(leaves.get(0));
    assertThat(Merkle.verifyInclusion(leaves.get(4), 4, 7, longer, root)).isFalse();
    for (int bit = 0; bit < 8; bit++) {
      List<byte[]> tampered = new ArrayList<>(proof);
      byte[] first = tampered.getFirst().clone();
      first[bit % first.length] ^= (byte) (1 << bit);
      tampered.set(0, first);
      assertThat(Merkle.verifyInclusion(leaves.get(4), 4, 7, tampered, root)).isFalse();
    }
    assertThat(Merkle.verifyInclusion(leaves.get(4), -1, 7, proof, root)).isFalse();
    assertThat(Merkle.verifyInclusion(leaves.get(4), 7, 7, proof, root)).isFalse();
    assertThat(Merkle.verifyInclusion(leaves.get(4), 4, 7, proof, Merkle.root(ctLeafHashes(6))))
        .isFalse();
  }

  /**
   * A prova sozinha não fixa o tamanho: a da folha 4 de uma árvore de 7 também verifica com tamanho
   * 8, porque o caminho tem o mesmo formato. Por isso o verificador recalcula a raiz com todas as
   * folhas.
   */
  @Test
  void inclusionProofAloneDoesNotFixTheTreeSize() {
    List<byte[]> leaves = ctLeafHashes(7);
    byte[] root = Merkle.root(leaves);
    List<byte[]> proof = Merkle.inclusionProof(leaves, 4);

    assertThat(Merkle.verifyInclusion(leaves.get(4), 4, 8, proof, root)).isTrue();
    assertThat(Merkle.root(leaves.subList(0, 6))).isNotEqualTo(root);
  }

  @Test
  void leafWithTheBytesOfAnInternalNodeDoesNotHashLikeTheNode() {
    byte[] left = Merkle.leafHash(new byte[] {1});
    byte[] right = Merkle.leafHash(new byte[] {2});
    byte[] concatenated = new byte[64];
    System.arraycopy(left, 0, concatenated, 0, 32);
    System.arraycopy(right, 0, concatenated, 32, 32);

    assertThat(Merkle.leafHash(concatenated)).isNotEqualTo(Merkle.nodeHash(left, right));
    assertThat(Merkle.root(List.of(left, right))).isEqualTo(Merkle.nodeHash(left, right));
  }

  @Test
  void oddNodeIsNotDuplicated() {
    List<byte[]> three = ctLeafHashes(3);
    List<byte[]> withLastRepeated = new ArrayList<>(three);
    withLastRepeated.add(three.get(2));

    assertThat(Merkle.root(three)).isNotEqualTo(Merkle.root(withLastRepeated));
    assertThat(Merkle.root(three))
        .isEqualTo(Merkle.nodeHash(Merkle.nodeHash(three.get(0), three.get(1)), three.get(2)));
  }

  @Test
  void emptyListHasTheRootOfTheEmptyStringAndNoProof() {
    assertThat(HEX.formatHex(Merkle.root(List.of())))
        .isEqualTo("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855");
    assertThatThrownBy(() -> Merkle.inclusionProof(List.of(), 0))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void leafDataIsTheJcsOfHashScopeAndSeq() {
    UUID id = UUID.fromString("0195f3a0-0000-7000-8000-000000000001");
    AnchorLeaf leaf = new AnchorLeaf(AuditScope.envelope(id), 12, "ab".repeat(32));

    assertThat(new String(leaf.data(), StandardCharsets.UTF_8))
        .isEqualTo(
            "{\"hash\":\""
                + "ab".repeat(32)
                + "\",\"scope\":\"envelope:0195f3a0-0000-7000-8000-000000000001\",\"seq\":12}");
    assertThat(leaf.hash()).isEqualTo(Merkle.leafHash(leaf.data()));
    assertThat(new AnchorLeaf(AuditScope.envelope(id), 13, "ab".repeat(32)).hash())
        .isNotEqualTo(leaf.hash());
  }

  @Test
  void leavesAreOrderedByTheOpaqueScopeInUtf16Units() {
    UUID low = UUID.fromString("00000000-0000-7000-8000-000000000001");
    UUID high = UUID.fromString("ffffffff-0000-7000-8000-000000000001");
    AnchorLeaf envelopeHigh = new AnchorLeaf(AuditScope.envelope(high), 1, "aa".repeat(32));
    AnchorLeaf account = new AnchorLeaf(AuditScope.account(high), 1, "bb".repeat(32));
    AnchorLeaf envelopeLow = new AnchorLeaf(AuditScope.envelope(low), 1, "cc".repeat(32));
    AnchorLeaf organization = new AnchorLeaf(AuditScope.organization(low), 1, "dd".repeat(32));

    assertThat(AnchorLeaf.sorted(List.of(organization, envelopeHigh, account, envelopeLow)))
        .containsExactly(account, envelopeLow, envelopeHigh, organization);
  }

  /** {@code created_at} em ISO-8601 UTC, fixado por valores literais, com e sem fração. */
  @ParameterizedTest(name = "{0}")
  @CsvSource({
    "2026-12-19T10:00:00Z, 2026-12-19T10:00:00Z",
    "2026-12-19T10:00:00.500Z, 2026-12-19T10:00:00.500Z",
    "2026-12-19T10:00:00.123456Z, 2026-12-19T10:00:00.123456Z",
    "2026-12-19T10:00:00.120Z, 2026-12-19T10:00:00.120Z",
    "2026-12-19T10:00:00.000010Z, 2026-12-19T10:00:00.000010Z",
  })
  void createdAtIsWrittenInUtcUpToMicroseconds(String instant, String expected) {
    assertThat(CheckpointHeader.formatCreatedAt(Instant.parse(instant))).isEqualTo(expected);
  }

  @Test
  void headerIsTheJcsOfItsSixFieldsAndRefusesNanoseconds() {
    CheckpointHeader header =
        new CheckpointHeader(
            "production", 7, Instant.parse("2026-12-19T10:00:00.5Z"), 3, "ab".repeat(32), null);

    assertThat(header.canonicalText())
        .isEqualTo(
            "{\"created_at\":\"2026-12-19T10:00:00.500Z\",\"environment\":\"production\",\"id\":7,"
                + "\"leaf_count\":3,\"merkle_root\":\""
                + "ab".repeat(32)
                + "\",\"prev_checkpoint_hash\":null}");
    assertThat(header.hash())
        .isEqualTo(
            HEX.formatHex(
                Merkle.sha256().digest(header.canonicalText().getBytes(StandardCharsets.UTF_8))));
    assertThat(
            new CheckpointHeader(
                    "sandbox", 7, Instant.parse("2026-12-19T10:00:00.5Z"), 3, "ab".repeat(32), null)
                .hash())
        .isNotEqualTo(header.hash());
    assertThatThrownBy(() ->
            new CheckpointHeader(
                "production",
                1,
                Instant.parse("2026-12-19T10:00:00.000000001Z"),
                0,
                "ab".repeat(32),
                null))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
