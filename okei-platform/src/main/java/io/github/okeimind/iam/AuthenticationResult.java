package io.github.okeimind.iam;

import java.util.Objects;

/**
 * Resultado da autenticação por chave de API: o ator, ou uma recusa sem motivo detalhado.
 *
 * <p>As recusas não dizem o que falhou. {@link Refusal#UNAUTHENTICATED} cobre cabeçalho ausente,
 * chave malformada, {@code key_id} inexistente, segredo errado, prefixo de outro ambiente,
 * credencial revogada e expirada; {@link Refusal#FORBIDDEN}, organização ou conta desativadas;
 * {@link Refusal#NOT_FOUND}, conta-alvo que a credencial não enxerga; {@link Refusal#LIMITED},
 * credencial recusada pelo {@link CredentialCheckpoint}.
 */
public sealed interface AuthenticationResult {

  /** Credencial aceita. */
  record Authenticated(RequestActor actor) implements AuthenticationResult {

    public Authenticated {
      Objects.requireNonNull(actor, "actor");
    }
  }

  /** Recusa, com a resposta HTTP que ela pede: 401, 403, 404 ou 429. */
  enum Refusal implements AuthenticationResult {
    /** 401. */
    UNAUTHENTICATED,
    /** 403. */
    FORBIDDEN,
    /** 404. */
    NOT_FOUND,
    /** 429: o {@link CredentialCheckpoint} recusou a credencial. */
    LIMITED
  }
}
