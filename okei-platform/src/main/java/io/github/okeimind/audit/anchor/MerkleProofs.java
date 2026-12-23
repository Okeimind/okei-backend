package io.github.okeimind.audit.anchor;

import io.github.okeimind.audit.verify.Merkle;
import java.util.ArrayList;
import java.util.List;

/**
 * Raiz e provas de inclusão de todas as folhas de uma vez, na árvore da RFC 9162 do {@link Merkle}.
 * Cada nó interno é calculado uma vez e o irmão dele entra na prova de cada folha da outra metade,
 * da folha para a raiz: as mesmas provas de {@link Merkle#inclusionProof}, sem recalcular a
 * subárvore para cada folha (10.000 folhas em vez de 10.000 vezes a árvore inteira).
 */
final class MerkleProofs {

  /** Raiz e, para cada folha, os hashes irmãos da folha para a raiz. */
  record Tree(byte[] root, List<List<byte[]>> proofs) {}

  private MerkleProofs() {}

  static Tree of(List<byte[]> leafHashes) {
    List<List<byte[]>> proofs = new ArrayList<>(leafHashes.size());
    for (int i = 0; i < leafHashes.size(); i++) {
      proofs.add(new ArrayList<>());
    }
    if (leafHashes.isEmpty()) {
      return new Tree(Merkle.root(leafHashes), proofs);
    }
    return new Tree(subtree(leafHashes, 0, leafHashes.size(), proofs), proofs);
  }

  private static byte[] subtree(List<byte[]> leaves, int from, int to, List<List<byte[]>> proofs) {
    int n = to - from;
    if (n == 1) {
      return leaves.get(from);
    }
    int k = Integer.highestOneBit(n - 1);
    byte[] left = subtree(leaves, from, from + k, proofs);
    byte[] right = subtree(leaves, from + k, to, proofs);
    for (int i = from; i < from + k; i++) {
      proofs.get(i).add(right);
    }
    for (int i = from + k; i < to; i++) {
      proofs.get(i).add(left);
    }
    return Merkle.nodeHash(left, right);
  }
}
