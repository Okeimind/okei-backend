package io.github.okeimind.api.ratelimit;

import jakarta.servlet.http.HttpServletResponse;

/**
 * Cabeçalhos de limite restante, os mesmos nomes do contrato. Toda resposta que passou pelo
 * limitador, de sucesso ou de erro, recebe os três por {@link #write}, o único lugar que os
 * escreve.
 *
 * <ul>
 *   <li>{@value #LIMIT}: requisições por minuto da credencial.
 *   <li>{@value #REMAINING}: fichas no balde depois do consumo desta requisição.
 *   <li>{@value #RESET}: segundos, arredondados para cima, até o balde voltar a ter ficha; 0 quando
 *       ainda tem.
 * </ul>
 */
public final class RateLimitHeaders {

  /** Requisições por minuto. */
  public static final String LIMIT = "X-RateLimit-Limit";

  /** Fichas restantes. */
  public static final String REMAINING = "X-RateLimit-Remaining";

  /** Segundos até a próxima ficha. */
  public static final String RESET = "X-RateLimit-Reset";

  private RateLimitHeaders() {}

  /** Tira os três cabeçalhos; pelo contrato do servlet, o valor nulo remove o cabeçalho. */
  static void clear(HttpServletResponse response) {
    response.setHeader(LIMIT, null);
    response.setHeader(REMAINING, null);
    response.setHeader(RESET, null);
  }

  /** Escreve os três cabeçalhos da cota. */
  static void write(HttpServletResponse response, RateLimitQuota quota) {
    response.setHeader(LIMIT, Long.toString(quota.limitPerMinute()));
    response.setHeader(REMAINING, Long.toString(quota.remaining()));
    response.setHeader(RESET, Long.toString(quota.resetSeconds()));
  }
}
