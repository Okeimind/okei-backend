package io.github.okeimind.api.ratelimit;

import io.github.okeimind.api.error.AccessErrorResponses;
import io.github.okeimind.shared.DomainException;
import io.github.okeimind.shared.ErrorStatus;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.Duration;
import java.util.List;
import tools.jackson.databind.json.JsonMapper;

/**
 * Respostas do limite: os cabeçalhos de limite restante, escritos assim que o limitador decide,
 * antes de qualquer outra resposta da requisição, e o 429 {@value #CODE} com {@code Retry-After},
 * pelo montador único das respostas de erro dos filtros.
 */
public final class RateLimitResponses {

  /** Código do erro do 429. */
  public static final String CODE = "rate_limited";

  private static final String MESSAGE = "Limite de requisições excedido.";

  private RateLimitResponses() {}

  /** Os três cabeçalhos da cota da decisão; nada quando a requisição segue sem limite. */
  public static void writeHeaders(HttpServletResponse response, RateLimitDecision decision) {
    switch (decision) {
      case RateLimitDecision.Allowed allowed -> RateLimitHeaders.write(response, allowed.quota());
      case RateLimitDecision.Limited limited -> RateLimitHeaders.write(response, limited.quota());
      case RateLimitDecision.Unlimited unlimited -> {}
    }
  }

  /**
   * Tira os cabeçalhos da cota da resposta que vai sair 401: o 401 não os leva, nem quando a
   * credencial deixou de valer depois de a autenticação a aceitar.
   */
  public static void clearHeaders(HttpServletResponse response) {
    RateLimitHeaders.clear(response);
  }

  /** O 429 da decisão, no modelo de erro, com {@code Retry-After} e os cabeçalhos da cota. */
  public static void writeLimited(
      HttpServletRequest request,
      HttpServletResponse response,
      RateLimitDecision.Limited limited,
      JsonMapper json)
      throws IOException {
    RateLimitHeaders.write(response, limited.quota());
    writeRetryLater(request, response, limited.retryAfter(), json);
  }

  /**
   * O 429 dos baldes por endereço e das falhas de autenticação, só com {@code Retry-After}: os
   * cabeçalhos da cota são da credencial.
   */
  public static void writeRetryLater(
      HttpServletRequest request, HttpServletResponse response, Duration wait, JsonMapper json)
      throws IOException {
    DomainException refused =
        new DomainException(ErrorStatus.TOO_MANY_REQUESTS, CODE, MESSAGE, List.of(), wait);
    AccessErrorResponses.write(AccessErrorResponses.domain(request, refused), response, json);
  }
}
