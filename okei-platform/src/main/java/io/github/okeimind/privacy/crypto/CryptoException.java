package io.github.okeimind.privacy.crypto;

/**
 * Falha do HMAC da trilha ou da cifra de campo e de imagem. A mensagem é fixa: nunca traz o valor
 * em claro, o texto cifrado, o HMAC, a chave nem o {@code key_ref}, e a causa do JCE não é anexada.
 */
public abstract sealed class CryptoException extends RuntimeException
    permits CiphertextAuthenticationException,
        CiphertextFormatException,
        InvalidBindingException,
        CryptoInputRejectedException,
        SignerKeyUnavailableException {

  private static final long serialVersionUID = 1L;

  CryptoException(String message) {
    super(message);
  }
}
