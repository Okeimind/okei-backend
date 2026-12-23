package io.github.okeimind.audit.anchor;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.audit.verify.Merkle;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** As provas montadas de uma vez são as do {@link Merkle}, e cada uma leva à raiz. */
class MerkleProofsTest {

  @Test
  void proofsAndRootAreTheOnesOfTheMerkleTreeForEverySizeUpTo70() {
    for (int size = 0; size <= 70; size++) {
      List<byte[]> leaves = new ArrayList<>();
      for (int i = 0; i < size; i++) {
        leaves.add(Merkle.leafHash(("leaf " + i).getBytes(StandardCharsets.UTF_8)));
      }
      MerkleProofs.Tree tree = MerkleProofs.of(leaves);
      assertThat(tree.root()).as("size %d", size).isEqualTo(Merkle.root(leaves));
      for (int i = 0; i < size; i++) {
        List<byte[]> expected = Merkle.inclusionProof(leaves, i);
        List<byte[]> actual = tree.proofs().get(i);
        assertThat(actual).as("size %d leaf %d", size, i).hasSameSizeAs(expected);
        for (int j = 0; j < expected.size(); j++) {
          assertThat(actual.get(j)).isEqualTo(expected.get(j));
        }
        assertThat(Merkle.verifyInclusion(leaves.get(i), i, size, actual, tree.root())).isTrue();
      }
    }
  }
}
