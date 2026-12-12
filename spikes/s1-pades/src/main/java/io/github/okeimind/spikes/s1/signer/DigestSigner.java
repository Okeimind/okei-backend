package io.github.okeimind.spikes.s1.signer;

import java.io.IOException;
import java.io.InputStream;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.security.interfaces.RSAPrivateKey;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Assina um digest já calculado com a chave de selo.
 *
 * <p>A entrada é só o digest e o identificador do algoritmo. O assinante confere o tamanho do
 * digest, monta o {@code DigestInfo} e aplica a chave RSA com {@code NONEwithRSA}, o que dá a mesma
 * assinatura PKCS#1 v1.5 que {@code SHA256withRSA} daria sobre os dados originais. A classe usa só
 * o JDK, sem PDFBox nem DSS.
 */
public final class DigestSigner {

  private static final String RAW_RSA = "NONEwithRSA";

  private final PrivateKey privateKey;
  private final List<X509Certificate> certificateChain;

  private DigestSigner(PrivateKey privateKey, List<X509Certificate> certificateChain) {
    this.privateKey = privateKey;
    this.certificateChain = List.copyOf(certificateChain);
  }

  /** Abre a entrada {@code alias} de um PKCS#12 em memória. A senha não é guardada. */
  public static DigestSigner fromPkcs12(InputStream pkcs12, char[] password, String alias)
      throws IOException {
    try {
      KeyStore keyStore = KeyStore.getInstance("PKCS12");
      keyStore.load(pkcs12, password);
      if (!(keyStore.getKey(alias, password) instanceof RSAPrivateKey key)) {
        throw new IOException("RSA key entry " + alias + " not found");
      }
      Certificate[] chain = keyStore.getCertificateChain(alias);
      if (chain == null || chain.length == 0) {
        throw new IOException("Certificate chain of " + alias + " not found");
      }
      List<X509Certificate> certificates = new ArrayList<>();
      for (Certificate certificate : chain) {
        certificates.add((X509Certificate) certificate);
      }
      return new DigestSigner(key, certificates);
    } catch (GeneralSecurityException e) {
      throw new IOException("Could not open PKCS#12 entry " + alias, e);
    }
  }

  /** Cadeia pública do certificado de selo, da folha à raiz. */
  public List<X509Certificate> certificateChain() {
    return certificateChain;
  }

  /**
   * Assina o digest.
   *
   * @throws IllegalArgumentException se o digest não tem o tamanho exato do algoritmo
   */
  public byte[] sign(byte[] digest, SignatureAlgorithmId algorithm) {
    Objects.requireNonNull(digest, "digest");
    Objects.requireNonNull(algorithm, "algorithm");
    if (digest.length != algorithm.digestLength()) {
      throw new IllegalArgumentException(
          "Digest must have " + algorithm.digestLength() + " bytes, got " + digest.length);
    }
    try {
      Signature signature = Signature.getInstance(RAW_RSA);
      signature.initSign(privateKey);
      signature.update(algorithm.digestInfo(digest));
      return signature.sign();
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException("Raw RSA signature failed", e);
    }
  }
}
