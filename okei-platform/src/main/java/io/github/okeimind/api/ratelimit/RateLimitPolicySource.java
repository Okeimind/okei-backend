package io.github.okeimind.api.ratelimit;

import io.github.okeimind.iam.CredentialIdentity;

/**
 * Fonte dos valores da política de limite de uma requisição. Devolve os números crus; quem os
 * confere é o {@link RateLimitPolicyResolver}, que troca um valor inválido pelo padrão. A fonte de
 * produção devolve sempre o padrão; o valor por conta, gravado e editável, entra com a coluna em
 * {@code account}.
 */
@FunctionalInterface
public interface RateLimitPolicySource {

  /** A fonte que devolve a política padrão para toda requisição. */
  RateLimitPolicySource DEFAULT =
      identity -> new Values(RateLimitPolicy.DEFAULT.perMinute(), RateLimitPolicy.DEFAULT.burst());

  /** Valores da política para a credencial da requisição. */
  Values valuesFor(CredentialIdentity identity);

  /**
   * Números crus de uma política, ainda sem conferência.
   *
   * @param perMinute fichas por minuto
   * @param burst capacidade do balde
   */
  record Values(long perMinute, long burst) {}
}
