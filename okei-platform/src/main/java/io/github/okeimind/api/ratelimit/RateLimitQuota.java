package io.github.okeimind.api.ratelimit;

/**
 * Cota de uma credencial depois do consumo, como sai nos {@link RateLimitHeaders}.
 *
 * @param limitPerMinute requisições por minuto da política
 * @param remaining fichas no balde
 * @param resetSeconds segundos até o balde voltar a ter ficha; 0 quando ainda tem
 */
public record RateLimitQuota(long limitPerMinute, long remaining, long resetSeconds) {}
