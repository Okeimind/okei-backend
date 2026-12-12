package io.github.okeimind.privacy;

/**
 * Falha do material de chave do signatário. A mensagem nunca traz bytes de chave, de {@code
 * wrapped_key}, de AAD nem da chave mestra, e a causa do JCE não é anexada.
 */
public abstract sealed class KeyMaterialException extends RuntimeException
    permits SignerKeyNotFoundException, KeyUnwrapException, KeystoreAccessException {

  private static final long serialVersionUID = 1L;

  KeyMaterialException(String message) {
    super(message);
  }
}
