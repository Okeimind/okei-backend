package io.github.okeimind.sealing.signer;

import io.github.okeimind.sealing.protocol.SignResponse;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Chave de selo aberta, só em memória. Nenhum método devolve a chave: ela só é aplicada aos bytes
 * que o {@link DigestSigner} monta.
 */
final class SealKey {

  private static final String RAW_RSA = "NONEwithRSA";

  private final PrivateKey privateKey;
  private final List<X509Certificate> chain;
  private final CertificateId certificate;

  private SealKey(PrivateKey privateKey, List<X509Certificate> chain)
      throws GeneralSecurityException {
    this.privateKey = privateKey;
    this.chain = List.copyOf(chain);
    this.certificate = CertificateId.of(chain.getFirst());
  }

  /**
   * Lê a única entrada de chave do PKCS#12, em memória. A senha não é guardada e o {@code KeyStore}
   * é descartado.
   */
  static SealKey fromPkcs12(byte[] content, int offset, int length, char[] password)
      throws GeneralSecurityException {
    KeyStore keyStore = KeyStore.getInstance("PKCS12");
    try {
      keyStore.load(new ByteArrayInputStream(content, offset, length), password);
    } catch (IOException e) {
      throw new GeneralSecurityException("unreadable PKCS#12");
    }
    List<String> keys = new ArrayList<>();
    for (String alias : Collections.list(keyStore.aliases())) {
      if (keyStore.isKeyEntry(alias)) {
        keys.add(alias);
      }
    }
    if (keys.size() != 1
        || !(keyStore.getKey(keys.getFirst(), password) instanceof RSAPrivateKey key)) {
      throw new GeneralSecurityException("expected one RSA key entry");
    }
    Certificate[] entryChain = keyStore.getCertificateChain(keys.getFirst());
    if (entryChain == null || entryChain.length == 0) {
      throw new GeneralSecurityException("the key entry has no certificate");
    }
    List<X509Certificate> chain = new ArrayList<>();
    for (Certificate certificate : entryChain) {
      chain.add((X509Certificate) certificate);
    }
    if (!(chain.getFirst().getPublicKey() instanceof RSAPublicKey publicKey)
        || !publicKey.getModulus().equals(key.getModulus())) {
      throw new GeneralSecurityException("the certificate does not belong to the key");
    }
    if ((key.getModulus().bitLength() + 7) / 8 > SignResponse.MAX_SIGNATURE_LENGTH) {
      throw new GeneralSecurityException("the key is larger than the protocol allows");
    }
    return new SealKey(key, chain);
  }

  /** Cadeia pública, do certificado de selo para cima, como está no PKCS#12. */
  List<X509Certificate> chain() {
    return chain;
  }

  CertificateId certificate() {
    return certificate;
  }

  /** Aplica a chave a uma estrutura {@code DigestInfo} já montada. */
  byte[] signDigestInfo(byte[] digestInfo) throws GeneralSecurityException {
    Signature signature = Signature.getInstance(RAW_RSA);
    signature.initSign(privateKey);
    signature.update(digestInfo);
    return signature.sign();
  }

  @Override
  public String toString() {
    return "SealKey[redacted]";
  }
}
