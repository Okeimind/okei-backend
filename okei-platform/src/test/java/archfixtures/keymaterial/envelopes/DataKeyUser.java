package archfixtures.keymaterial.envelopes;

import archfixtures.keymaterial.privacy.KmsPort;

/** Isca: pede a KEK de dados ao KMS fora da privacy. */
public class DataKeyUser {
  public int size(KmsPort kms) {
    return kms.generateDataKey(new byte[0]).plaintext().length;
  }
}
