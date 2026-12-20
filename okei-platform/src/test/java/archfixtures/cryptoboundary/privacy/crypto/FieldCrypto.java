package archfixtures.cryptoboundary.privacy.crypto;

import archfixtures.cryptoboundary.privacy.KeyService;
import java.security.MessageDigest;

/** Conforme: chega à chave pelo serviço de chaves e só expõe texto cifrado em byte[]. */
public class FieldCrypto {
  private final KeyService keys;

  public FieldCrypto(KeyService keys) {
    this.keys = keys;
  }

  public byte[] encrypt(String keyRef, String value) {
    byte[] key = keys.subkeys(keyRef).fieldEncryption();
    return MessageDigest.isEqual(key, key) ? new byte[29] : new byte[0];
  }

  public String decrypt(String keyRef, byte[] ciphertext) {
    return keys.subkeys(keyRef).toString() + ciphertext.length;
  }
}
