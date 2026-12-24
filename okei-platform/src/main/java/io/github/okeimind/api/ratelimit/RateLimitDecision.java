package io.github.okeimind.api.ratelimit;

import java.time.Duration;
import java.util.Objects;

/** Resultado do limitador para uma requisição. */
public sealed interface RateLimitDecision {

  /** Ficha consumida: a requisição segue, com os cabeçalhos da cota. */
  record Allowed(RateLimitQuota quota) implements RateLimitDecision {
    public Allowed {
      Objects.requireNonNull(quota, "quota");
    }
  }

  /**
   * Balde vazio: 429 com os cabeçalhos da cota e o {@code Retry-After}. A requisição recusada não
   * consome outra ficha.
   *
   * @param retryAfter espera até a próxima ficha, positiva e no máximo a janela completa do balde
   */
  record Limited(RateLimitQuota quota, Duration retryAfter) implements RateLimitDecision {
    public Limited {
      Objects.requireNonNull(quota, "quota");
      if (retryAfter.isNegative() || retryAfter.isZero()) {
        throw new IllegalArgumentException("retryAfter must be positive");
      }
    }
  }

  /**
   * Sem limite: o banco não decidiu e o mapa local da classe não tem lugar para a chave, ou a
   * aplicação não tem banco. A requisição segue sem os cabeçalhos da cota.
   */
  record Unlimited() implements RateLimitDecision {}
}
