package io.github.okeimind.sealing.signer;

import io.github.okeimind.sealing.protocol.SealAlgorithm;
import java.security.GeneralSecurityException;
import java.util.HexFormat;

/**
 * Assina um digest já calculado. Monta a estrutura {@code DigestInfo} do algoritmo e aplica a chave
 * RSA, o que dá a mesma assinatura PKCS#1 v1.5 que {@code SHA256withRSA} daria sobre os dados
 * originais.
 */
final class DigestSigner implements DigestSigning {

  /** {@code DigestInfo} do SHA-256 (OID 2.16.840.1.101.3.4.2.1) até o começo do digest. */
  private static final byte[] SHA256_DIGEST_INFO =
      HexFormat.of().parseHex("3031300d060960864801650304020105000420");

  private final SealKey key;

  DigestSigner(SealKey key) {
    this.key = key;
  }

  @Override
  public byte[] sign(SealAlgorithm algorithm, byte[] digest) {
    if (digest.length != algorithm.digestLength()) {
      throw new IllegalArgumentException("digest does not have the length of the algorithm");
    }
    byte[] prefix =
        switch (algorithm) {
          case RSA_PKCS1_SHA256 -> SHA256_DIGEST_INFO;
        };
    byte[] digestInfo = new byte[prefix.length + digest.length];
    System.arraycopy(prefix, 0, digestInfo, 0, prefix.length);
    System.arraycopy(digest, 0, digestInfo, prefix.length, digest.length);
    try {
      return key.signDigestInfo(digestInfo);
    } catch (GeneralSecurityException e) {
      LostClass.rethrow(e);
      throw new IllegalStateException("RSA signature failed");
    }
  }
}
