package io.github.okeimind.audit.verify;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Árvore de Merkle da RFC 9162 (Certificate Transparency 2.0), seção 2.1, com SHA-256. Tem os dois
 * lados: montar (raiz e provas, que o job de checkpoint usa) e verificar (prova de inclusão).
 *
 * <ul>
 *   <li>folha: {@code SHA-256(0x00 || dados da folha)};
 *   <li>nó interno: {@code SHA-256(0x01 || esquerda || direita)};
 *   <li>com {@code n > 1} folhas, a subárvore da esquerda tem as primeiras {@code k} folhas, com
 *       {@code k} a maior potência de 2 menor que {@code n}, e a da direita tem as demais. Nó ímpar
 *       não é duplicado: sobe sozinho até encontrar par;
 *   <li>a lista vazia tem a raiz {@code SHA-256("")}, a do checkpoint de batimento.
 * </ul>
 *
 * <p>Os prefixos distintos impedem que uma folha seja tomada por nó interno, e a ausência de
 * duplicação impede que duas listas de folhas diferentes tenham a mesma raiz. A prova de inclusão
 * sozinha não fixa o tamanho da árvore: quem verifica um checkpoint recalcula a raiz com todas as
 * folhas.
 */
public final class Merkle {

  /** Tamanho de um hash SHA-256, em bytes. */
  public static final int HASH_LENGTH = 32;

  private static final byte LEAF_PREFIX = 0x00;
  private static final byte NODE_PREFIX = 0x01;

  private Merkle() {}

  /** Hash da folha: {@code SHA-256(0x00 || dados)}. */
  public static byte[] leafHash(byte[] leafData) {
    Objects.requireNonNull(leafData, "leafData");
    MessageDigest digest = sha256();
    digest.update(LEAF_PREFIX);
    digest.update(leafData);
    return digest.digest();
  }

  /** Hash do nó interno: {@code SHA-256(0x01 || esquerda || direita)}. */
  public static byte[] nodeHash(byte[] left, byte[] right) {
    MessageDigest digest = sha256();
    digest.update(NODE_PREFIX);
    digest.update(left);
    digest.update(right);
    return digest.digest();
  }

  /** Raiz da árvore com os hashes de folha dados, na ordem dada. */
  public static byte[] root(List<byte[]> leafHashes) {
    if (leafHashes.isEmpty()) {
      return sha256().digest();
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

  /**
   * Verificação da prova de inclusão, pelo algoritmo da seção 2.1.3.2 da RFC 9162. Recusa índice
   * fora da árvore, prova curta ou longa demais e prova com algum hash fora do tamanho do SHA-256.
   */
  public static boolean verifyInclusion(
      byte[] leafHash, long index, long treeSize, List<byte[]> proof, byte[] root) {
    if (index < 0 || index >= treeSize || leafHash.length != HASH_LENGTH) {
      return false;
    }
    long fn = index;
    long sn = treeSize - 1;
    byte[] r = leafHash;
    for (byte[] p : proof) {
      if (sn == 0 || p.length != HASH_LENGTH) {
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
    return sn == 0 && MessageDigest.isEqual(r, root);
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

  /** Maior potência de 2 estritamente menor que {@code n}, com {@code n > 1}. */
  static int largestPowerOfTwoBelow(int n) {
    return Integer.highestOneBit(n - 1);
  }

  static MessageDigest sha256() {
    try {
      return MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 is not available", e);
    }
  }
}
