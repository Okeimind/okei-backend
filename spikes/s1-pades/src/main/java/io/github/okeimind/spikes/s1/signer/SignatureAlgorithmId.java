package io.github.okeimind.spikes.s1.signer;

import java.util.HexFormat;

/**
 * Algoritmo pedido ao assinante. Cada valor fixa o tamanho do digest e o prefixo DER da estrutura
 * {@code DigestInfo} que a assinatura RSA PKCS#1 v1.5 embrulha antes de aplicar a chave.
 */
public enum SignatureAlgorithmId {
  /**
   * RSA PKCS#1 v1.5 com SHA-256. O prefixo é o {@code DigestInfo} do OID 2.16.840.1.101.3.4.2.1.
   */
  RSA_PKCS1_SHA256(32, "3031300d060960864801650304020105000420");

  private final int digestLength;
  private final byte[] digestInfoPrefix;

  SignatureAlgorithmId(int digestLength, String digestInfoPrefixHex) {
    this.digestLength = digestLength;
    this.digestInfoPrefix = HexFormat.of().parseHex(digestInfoPrefixHex);
  }

  /** Tamanho exato, em bytes, do digest aceito. */
  public int digestLength() {
    return digestLength;
  }

  byte[] digestInfo(byte[] digest) {
    byte[] encoded = new byte[digestInfoPrefix.length + digest.length];
    System.arraycopy(digestInfoPrefix, 0, encoded, 0, digestInfoPrefix.length);
    System.arraycopy(digest, 0, encoded, digestInfoPrefix.length, digest.length);
    return encoded;
  }
}
