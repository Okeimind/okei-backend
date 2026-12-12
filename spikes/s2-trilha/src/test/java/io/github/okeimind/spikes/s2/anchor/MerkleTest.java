package io.github.okeimind.spikes.s2.anchor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.spikes.s2.trail.Sha256;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Árvore de Merkle da RFC 9162: vetores do Certificate Transparency e provas de inclusão. */
class MerkleTest {

  private static final HexFormat HEX = HexFormat.of();

  // Folhas de teste do Certificate Transparency, em hexadecimal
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
  void leafAndNodeUseDistinctPrefixes() {
    byte[] left = Sha256.digest(new byte[] {1});
    byte[] right = Sha256.digest(new byte[] {2});
    byte[] concatenated = new byte[64];
    System.arraycopy(left, 0, concatenated, 0, 32);
    System.arraycopy(right, 0, concatenated, 32, 32);

    // Uma folha cujos dados são dois hashes não tem o hash do nó com esses dois filhos
    assertThat(Merkle.leafHash(concatenated)).isNotEqualTo(Merkle.nodeHash(left, right));
    // Uma árvore de uma folha não tem como raiz o próprio hash de nó
    assertThat(Merkle.root(List.of(Merkle.nodeHash(left, right))))
        .isEqualTo(Merkle.nodeHash(left, right));
  }

  @Test
  void oddLeafIsNotDuplicated() {
    List<byte[]> three = ctLeafHashes(3);
    List<byte[]> withLastRepeated = new ArrayList<>(three);
    withLastRepeated.add(three.get(2));

    // Com duplicação do nó ímpar, as duas listas teriam a mesma raiz
    assertThat(Merkle.root(three)).isNotEqualTo(Merkle.root(withLastRepeated));
    assertThat(Merkle.root(three))
        .isEqualTo(Merkle.nodeHash(Merkle.nodeHash(three.get(0), three.get(1)), three.get(2)));
  }

  @Test
  void everyInclusionProofVerifiesForTreesUpTo33Leaves() {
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
  void inclusionProofFailsForAnotherLeafIndexSizeProofOrRoot() {
    List<byte[]> leaves = ctLeafHashes(7);
    byte[] root = Merkle.root(leaves);
    List<byte[]> proof = Merkle.inclusionProof(leaves, 4);
    assertThat(Merkle.verifyInclusion(leaves.get(4), 4, 7, proof, root)).isTrue();

    assertThat(Merkle.verifyInclusion(leaves.get(5), 4, 7, proof, root)).isFalse();
    assertThat(Merkle.verifyInclusion(leaves.get(4), 5, 7, proof, root)).isFalse();
    assertThat(Merkle.verifyInclusion(leaves.get(4), 4, 6, proof, root)).isFalse();
    assertThat(Merkle.verifyInclusion(leaves.get(4), 4, 4, proof, root)).isFalse();
    // A prova sozinha não fixa o tamanho: com 8 folhas o caminho da folha 4 tem o mesmo formato.
    // Por isso o verificador recalcula a raiz com todas as folhas gravadas.
    assertThat(Merkle.verifyInclusion(leaves.get(4), 4, 8, proof, root)).isTrue();
    assertThat(Merkle.verifyInclusion(leaves.get(4), 4, 7, proof.subList(1, proof.size()), root))
        .isFalse();
    List<byte[]> tampered = new ArrayList<>(proof);
    byte[] first = tampered.getFirst().clone();
    first[0] ^= 1;
    tampered.set(0, first);
    assertThat(Merkle.verifyInclusion(leaves.get(4), 4, 7, tampered, root)).isFalse();
    assertThat(Merkle.verifyInclusion(leaves.get(4), 4, 7, proof, Merkle.root(ctLeafHashes(6))))
        .isFalse();
  }

  @Test
  void leafDataIsTheJcsOfScopeSeqAndHash() {
    AnchorLeaf leaf = new AnchorLeaf("envelope:a", 12, "ab".repeat(32));

    assertThat(new String(leaf.data(), StandardCharsets.UTF_8))
        .isEqualTo("{\"hash\":\"" + "ab".repeat(32) + "\",\"scope\":\"envelope:a\",\"seq\":12}");
    assertThat(leaf.hash()).isEqualTo(Merkle.leafHash(leaf.data()));
    assertThat(new AnchorLeaf("envelope:a", 13, "ab".repeat(32)).hash()).isNotEqualTo(leaf.hash());
  }

  @Test
  void emptyTreeHasTheRootOfTheEmptyListAndNoProof() {
    // RFC 9162, seção 2.1.1: MTH({}) = SHA-256()
    assertThat(HexFormat.of().formatHex(Merkle.root(List.of())))
        .isEqualTo("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855");
    assertThatThrownBy(() -> Merkle.inclusionProof(List.of(), 0))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
