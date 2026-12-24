package io.github.okeimind.iam;

import org.jspecify.annotations.Nullable;

/**
 * Ponto da autenticação logo depois de o segredo, o prefixo e a validade conferirem e antes das
 * checagens de organização, de conta e de conta-alvo. Quem chama a autenticação decide ali se a
 * requisição segue; recusada, a autenticação devolve {@link AuthenticationResult.Refusal#LIMITED}
 * sem consultar a conta-alvo.
 */
@FunctionalInterface
public interface CredentialCheckpoint {

  /** Deixa tudo seguir. */
  CredentialCheckpoint ADMIT_ALL = identity -> true;

  /** {@code true} para seguir com as checagens; {@code false} para recusar com 429. */
  boolean admit(CredentialIdentity identity);

  /**
   * A credencial não autenticou. É chamado uma vez, antes de a autenticação devolver {@link
   * AuthenticationResult.Refusal#UNAUTHENTICATED} e, havendo uma chave no formato, depois da
   * comparação do segredo.
   *
   * @param keyId o {@code key_id} apresentado, exista a credencial ou não; nulo quando a requisição
   *     não trouxe uma chave no formato
   */
  default void failed(@Nullable String keyId) {}
}
