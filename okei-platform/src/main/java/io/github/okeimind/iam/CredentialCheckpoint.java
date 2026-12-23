package io.github.okeimind.iam;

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
}
