package archfixtures.cryptoboundary.privacy.crypto;

import archfixtures.cryptoboundary.privacy.SignerSubkeys;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;

/** Isca: métodos públicos que devolvem ou recebem chave, subchave ou byte[] de chave. */
public class KeyLeakingCrypto {

  public KeyLeakingCrypto(SecretKey key) {
    key.getAlgorithm();
  }

  public byte[] subkey(String keyRef) {
    return new byte[32];
  }

  public void sealWith(byte[] key, String value) {
    value.length();
  }

  public SignerSubkeys subkeys(String keyRef) {
    return new SignerSubkeys();
  }

  public SecretKey secret() {
    return new SecretKeySpec(new byte[32], "AES");
  }

  byte[] packagePrivateIsNotPublic() {
    return new byte[0];
  }
}
