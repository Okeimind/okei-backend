package io.github.okeimind.privacy.crypto;

/** O primeiro byte do texto cifrado não é uma versão conhecida. Só a versão {@code 0x01} existe. */
public final class CiphertextFormatException extends CryptoException {

  private static final long serialVersionUID = 1L;

  CiphertextFormatException() {
    super("unknown ciphertext format version");
  }
}
