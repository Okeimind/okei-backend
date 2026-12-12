package io.github.okeimind.iam;

/**
 * Gerador de chaves de API novas.
 *
 * <p>A chave tem o formato {@code ak_live_<key_id>.<segredo>} em {@code production} e {@code
 * ak_test_<key_id>.<segredo>} em {@code sandbox}. O {@code key_id} tem 128 bits e o segredo 256
 * bits, os dois de gerador criptográfico. O formato está em {@code docs/dev/credenciais-de-api.md}.
 *
 * <p>O gerador não grava nada e não escreve em log. Quem grava a credencial guarda o {@code key_id}
 * e o {@link SecretHash}; a chave inteira sai uma única vez, para quem pediu a credencial.
 */
public interface ApiKeys {

  /**
   * Gera uma chave nova para o ambiente.
   *
   * @param environment {@code production} ou {@code sandbox}
   * @throws IllegalArgumentException se o ambiente for outro
   */
  GeneratedApiKey generate(String environment);
}
