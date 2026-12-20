package archfixtures.cryptoboundary.privacy.crypto;

import archfixtures.cryptoboundary.privacy.KmsPort;

/** Isca: abre a KEK pelo KMS, sem passar pelo serviço de chaves. */
public class KmsBackedCrypto {
  private final KmsPort kms;

  public KmsBackedCrypto(KmsPort kms) {
    this.kms = kms;
  }

  public int size() {
    return kms.unwrapDataKey(new byte[0]).length;
  }
}
