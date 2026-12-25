package io.github.okeimind.sealing.signer;

import java.io.IOException;
import java.security.AlgorithmParameters;
import java.security.GeneralSecurityException;
import java.security.cert.X509Certificate;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.PSSParameterSpec;
import java.util.Set;

/** Tamanho de chave e algoritmo de assinatura aceitos num certificado. */
final class CertificateStrength {

  static final int MIN_RSA_BITS = 2048;

  /**
   * RSA PKCS#1 v1.5 e ECDSA com SHA-256, SHA-384 ou SHA-512, Ed25519 e Ed448. É uma lista do que
   * passa: SHA-1, MD5 e o que não está nela ficam de fora.
   */
  private static final Set<String> ACCEPTED_SIGNATURES =
      Set.of(
          "1.2.840.113549.1.1.11",
          "1.2.840.113549.1.1.12",
          "1.2.840.113549.1.1.13",
          "1.2.840.10045.4.3.2",
          "1.2.840.10045.4.3.3",
          "1.2.840.10045.4.3.4",
          "1.3.101.112",
          "1.3.101.113");

  /** O RSASSA-PSS diz o hash nos parâmetros; sem eles, o padrão é SHA-1. */
  private static final String RSASSA_PSS = "1.2.840.113549.1.1.10";

  private static final Set<String> ACCEPTED_PSS_DIGESTS = Set.of("SHA-256", "SHA-384", "SHA-512");

  private CertificateStrength() {}

  static boolean hasStrongRsaKey(X509Certificate certificate) {
    return certificate.getPublicKey() instanceof RSAPublicKey key
        && key.getModulus().bitLength() >= MIN_RSA_BITS;
  }

  /** O piso é só para RSA: chave de curva passa, qualquer que seja o tamanho em bits. */
  static boolean hasNoWeakRsaKey(X509Certificate certificate) {
    return !(certificate.getPublicKey() instanceof RSAPublicKey) || hasStrongRsaKey(certificate);
  }

  static boolean hasStrongSignature(X509Certificate certificate) {
    String algorithm = certificate.getSigAlgOID();
    return RSASSA_PSS.equals(algorithm)
        ? hasStrongPssDigest(certificate.getSigAlgParams())
        : ACCEPTED_SIGNATURES.contains(algorithm);
  }

  private static boolean hasStrongPssDigest(byte[] encoded) {
    if (encoded == null) {
      return false;
    }
    try {
      AlgorithmParameters parameters = AlgorithmParameters.getInstance("RSASSA-PSS");
      parameters.init(encoded);
      return ACCEPTED_PSS_DIGESTS.contains(
          parameters.getParameterSpec(PSSParameterSpec.class).getDigestAlgorithm());
    } catch (GeneralSecurityException | IOException e) {
      return false;
    }
  }
}
