package io.github.okeimind.privacy.crypto;

/**
 * O texto cifrado não abre com o vínculo dado: bytes alterados, truncado, estendido, vazio, nonce
 * de outro texto, outra chave ou outra AAD (dono, conta, organização, ambiente, linha, tabela,
 * coluna ou uso). Nenhum byte de texto claro é devolvido.
 */
public final class CiphertextAuthenticationException extends CryptoException {

  private static final long serialVersionUID = 1L;

  CiphertextAuthenticationException() {
    super("ciphertext does not authenticate with its binding");
  }
}
