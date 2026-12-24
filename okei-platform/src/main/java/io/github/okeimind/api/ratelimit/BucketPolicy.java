package io.github.okeimind.api.ratelimit;

import java.time.Duration;

/**
 * Política de um balde: a capacidade e o reabastecimento contínuo, em fichas por minuto. A {@link
 * RateLimitPolicy} da credencial e a {@link PerMinutePolicy} das classes por endereço e das
 * tentativas inválidas seguem o mesmo caminho.
 */
interface BucketPolicy {

  /** Fichas acrescentadas por minuto, aos poucos. */
  long perMinute();

  /** Capacidade do balde. */
  long burst();

  /** Tempo de uma ficha. */
  default Duration perToken() {
    return Duration.ofMinutes(1).dividedBy(perMinute());
  }

  /** Tempo para o balde vazio encher: a janela completa. */
  default Duration window() {
    return Duration.ofMinutes(1).multipliedBy(burst()).dividedBy(perMinute());
  }
}
