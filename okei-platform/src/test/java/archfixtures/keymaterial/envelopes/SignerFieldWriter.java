package archfixtures.keymaterial.envelopes;

import archfixtures.keymaterial.privacy.KeyService;
import archfixtures.keymaterial.privacy.crypto.FieldCrypto;
import java.util.UUID;

/** Conforme: cria a chave do signatário e usa a cifra injetada. */
public class SignerFieldWriter {
  private final KeyService keys;
  private final FieldCrypto crypto;

  public SignerFieldWriter(KeyService keys, FieldCrypto crypto) {
    this.keys = keys;
    this.crypto = crypto;
  }

  public byte[] write(UUID account, String phone) {
    keys.create(account);
    return crypto.encrypt(phone);
  }
}
