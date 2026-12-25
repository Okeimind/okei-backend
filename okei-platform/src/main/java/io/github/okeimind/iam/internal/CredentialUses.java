package io.github.okeimind.iam.internal;

import io.github.okeimind.iam.RequestActor;
import java.time.Instant;

/** Recebe a anotação de cada requisição autenticada. Quem implementa não faz I/O nem espera. */
@FunctionalInterface
interface CredentialUses {

  /** Não anota nada: os papéis que não atendem a API. */
  CredentialUses NONE = (actor, at) -> {};

  /**
   * Anota uma requisição autenticada.
   *
   * @param actor a credencial e o escopo em que a requisição roda
   * @param at instante do {@code Clock}
   */
  void authenticated(RequestActor actor, Instant at);
}
