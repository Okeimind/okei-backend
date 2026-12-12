package io.github.okeimind.privacy;

/** A linha da chave não existe no keystore: nunca criada, ou destruída. */
public final class SignerKeyNotFoundException extends KeyMaterialException {

  private static final long serialVersionUID = 1L;

  public SignerKeyNotFoundException() {
    super("signer key not found in the keystore");
  }
}
