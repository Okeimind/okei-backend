package io.github.okeimind.spikes.s2.anchor;

import io.github.okeimind.spikes.s2.trail.Sha256;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Árvore de Merkle da RFC 9162 (Certificate Transparency 2.0), seção 2.1, com SHA-256.
 *
 * <ul>
 *   <li>folha: {@code SHA-256(0x00 || dados da folha)};
 *   <li>nó interno: {@code SHA-256(0x01 || esquerda || direita)};
 *   <li>com {@code n > 1} folhas, a subárvore da esquerda tem as primeiras {@code k} folhas, com
 *       {@code k} a maior potência de 2 menor que {@code n}, e a da direita tem as demais. Nó ímpar
 *       não é duplicado: ele sobe sozinho até encontrar um par.
 * </ul>
 *
 * <p>Os prefixos distintos impedem que uma folha seja tomada por um nó interno, e a ausência de
 * duplicação impede que duas listas de folhas diferentes tenham a mesma raiz.
 */
public final class Merkle {

  private static final byte LEAF_PREFIX = 0x00;
  private static final byte NODE_PREFIX = 0x01;

  private Merkle() {}

  public static byte[] leafHash(byte[] leafData) {
    return Sha256.digest(concat(new byte[] {LEAF_PREFIX}, leafData));
  }

  public static byte[] nodeHash(byte[] left, byte[] right) {
    return Sha256.digest(concat(new byte[] {NODE_PREFIX}, left, right));
  }

  /**
   * Raiz da árvore com os hashes de folha dados, na ordem dada. A lista vazia tem a raiz {@code
   * SHA-256("")}, como na seção 2.1.1 da RFC 9162: é a raiz do checkpoint de batimento.
   */
  public static byte[] root(List<byte[]> leafHashes) {
    if (leafHashes.isEmpty()) {
      return Sha256.digest(new byte[0]);
    }
    return subtreeRoot(leafHashes, 0, leafHashes.size());
  }

  /** Prova de inclusão da folha {@code index}: os hashes irmãos, da folha para a raiz. */
  public static List<byte[]> inclusionProof(List<byte[]> leafHashes, int index) {
    if (index < 0 || index >= leafHashes.size()) {
      throw new IllegalArgumentException("leaf index out of range");
    }
    List<byte[]> proof = new ArrayList<>();
    path(leafHashes, index, 0, leafHashes.size(), proof);
    return proof;
  }

  /** Verificação da prova de inclusão, como na seção 2.1.3.2 da RFC 9162. */
  public static boolean verifyInclusion(
      byte[] leafHash, long index, long treeSize, List<byte[]> proof, byte[] root) {
    if (index < 0 || index >= treeSize) {
      return false;
    }
    long fn = index;
    long sn = treeSize - 1;
    byte[] r = leafHash;
    for (byte[] p : proof) {
      if (sn == 0) {
        return false;
      }
      if ((fn & 1) == 1 || fn == sn) {
        r = nodeHash(p, r);
        if ((fn & 1) == 0) {
          while ((fn & 1) == 0 && fn != 0) {
            fn >>= 1;
            sn >>= 1;
          }
        }
      } else {
        r = nodeHash(r, p);
      }
      fn >>= 1;
      sn >>= 1;
    }
    return sn == 0 && Arrays.equals(r, root);
  }

  private static byte[] subtreeRoot(List<byte[]> leaves, int from, int to) {
    int n = to - from;
    if (n == 1) {
      return leaves.get(from);
    }
    int k = largestPowerOfTwoBelow(n);
    return nodeHash(subtreeRoot(leaves, from, from + k), subtreeRoot(leaves, from + k, to));
  }

  private static void path(List<byte[]> leaves, int index, int from, int to, List<byte[]> out) {
    int n = to - from;
    if (n == 1) {
      return;
    }
    int k = largestPowerOfTwoBelow(n);
    if (index < from + k) {
      path(leaves, index, from, from + k, out);
      out.add(subtreeRoot(leaves, from + k, to));
    } else {
      path(leaves, index, from + k, to, out);
      out.add(subtreeRoot(leaves, from, from + k));
    }
  }

  static int largestPowerOfTwoBelow(int n) {
    return Integer.highestOneBit(n - 1);
  }

  private static byte[] concat(byte[]... parts) {
    int length = 0;
    for (byte[] part : parts) {
      length += part.length;
    }
    byte[] out = new byte[length];
    int offset = 0;
    for (byte[] part : parts) {
      System.arraycopy(part, 0, out, offset, part.length);
      offset += part.length;
    }
    return out;
  }
}
