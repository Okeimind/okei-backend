package io.github.okeimind.api.ratelimit;

import java.time.Duration;

/**
 * Política do balde de uma conta: fichas por minuto (o reabastecimento contínuo) e rajada (a
 * capacidade do balde). Nenhuma política fica abaixo de {@link #FLOOR_PER_MINUTE} por minuto.
 *
 * @param perMinute fichas acrescentadas por minuto, aos poucos; pelo menos {@link
 *     #FLOOR_PER_MINUTE}
 * @param burst capacidade do balde, de 1 até {@code perMinute}
 */
public record RateLimitPolicy(long perMinute, long burst) {

  /** Piso de qualquer política, em requisições por minuto. */
  public static final long FLOOR_PER_MINUTE = 60;

  /** Política padrão: 600 por minuto, rajada de 100. */
  public static final RateLimitPolicy DEFAULT = new RateLimitPolicy(600, 100);

  private static final long NANOS_PER_MINUTE = Duration.ofMinutes(1).toNanos();

  public RateLimitPolicy {
    if (perMinute < FLOOR_PER_MINUTE) {
      throw new IllegalArgumentException(
          "rate limit below the floor of " + FLOOR_PER_MINUTE + " per minute");
    }
    if (burst < 1) {
      throw new IllegalArgumentException("rate limit burst must be at least 1");
    }
    if (burst > perMinute) {
      throw new IllegalArgumentException("rate limit burst above the limit per minute");
    }
  }

  /** Tempo de uma ficha. */
  Duration perToken() {
    return Duration.ofNanos(NANOS_PER_MINUTE / perMinute);
  }

  /** Tempo para o balde vazio encher: a janela completa, nunca acima de um minuto. */
  Duration window() {
    return Duration.ofNanos(Math.multiplyExact(burst, NANOS_PER_MINUTE) / perMinute);
  }
}
