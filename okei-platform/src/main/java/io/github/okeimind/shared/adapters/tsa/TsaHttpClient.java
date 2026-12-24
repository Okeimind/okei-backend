package io.github.okeimind.shared.adapters.tsa;

import io.github.okeimind.shared.TimestampEnvironment;
import io.github.okeimind.shared.TimestampRejectedException;
import io.github.okeimind.shared.TimestampUnavailableException;
import io.github.okeimind.shared.TimestampUnavailableException.Reason;
import io.github.okeimind.shared.outbound.OutboundClients;
import io.github.okeimind.shared.outbound.OutboundException;
import io.github.okeimind.shared.outbound.OutboundHttp;
import io.github.okeimind.shared.outbound.OutboundLimits;
import io.github.okeimind.shared.outbound.OutboundPost;
import io.github.okeimind.shared.outbound.OutboundReply;
import io.github.okeimind.shared.outbound.OutboundUse;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * Camada da TSA sobre o cliente de saída da plataforma ({@link OutboundHttp}), que resolve o nome,
 * confere os endereços, conecta e impõe os prazos e o teto da resposta. Seguro para uso
 * concorrente.
 *
 * <p>Daqui são só as regras da TSA: o pedido vai só à URL configurada do ambiente; o cabeçalho
 * {@code Authorization} só vai por {@code https}; o prazo da troca inteira é {@code connectTimeout
 * + readTimeout}; e toda falha vira {@link TimestampUnavailableException} ou {@link
 * TimestampRejectedException}, sem causa e sem o texto da resposta.
 */
final class TsaHttpClient implements AutoCloseable {

  static final String TIMESTAMP_QUERY = "application/timestamp-query";

  private final OutboundHttp http;
  private final Duration maxRetryAfter;
  private final Clock clock;

  private TsaHttpClient(OutboundHttp http, Duration maxRetryAfter, Clock clock) {
    this.http = http;
    this.maxRetryAfter = maxRetryAfter;
    this.clock = clock;
  }

  static TsaHttpClient open(TsaProperties properties, Clock clock, OutboundClients outbound) {
    OutboundHttp http =
        outbound.open(
            OutboundUse.TSA,
            new OutboundLimits(
                properties.connectTimeout().plus(properties.readTimeout()),
                properties.connectTimeout(),
                properties.readTimeout(),
                (int) properties.maxResponseSize().toBytes(),
                properties.maxLookups(),
                properties.maxConnections()));
    return new TsaHttpClient(http, properties.maxRetryAfter(), clock);
  }

  /** Envia o pedido de carimbo e devolve o corpo da resposta 2xx. */
  byte[] post(TsaEndpoint endpoint, byte[] timestampQuery) {
    TimestampEnvironment environment = endpoint.environment();
    String authorization = endpoint.authorization();
    Map<String, String> headers =
        authorization != null && endpoint.https()
            ? Map.of("Authorization", authorization)
            : Map.of();
    OutboundReply reply;
    try {
      reply =
          http.exchange(new OutboundPost(endpoint.url(), TIMESTAMP_QUERY, headers, timestampQuery));
    } catch (OutboundException e) {
      throw new TimestampUnavailableException(environment, reasonOf(e));
    }
    int status = reply.status();
    if (status >= 200 && status < 300) {
      return reply.body();
    }
    if (status == 429 || status == 503) {
      throw new TimestampUnavailableException(
          environment, Reason.HTTP_STATUS, retryAfter(reply.retryAfter()));
    }
    if (status >= 400 && status < 500) {
      throw new TimestampRejectedException(
          environment, TimestampRejectedException.Reason.HTTP_STATUS);
    }
    throw new TimestampUnavailableException(environment, Reason.HTTP_STATUS);
  }

  private static Reason reasonOf(OutboundException failure) {
    return switch (failure.reason()) {
      case BLOCKED_ADDRESS -> Reason.BLOCKED_ADDRESS;
      case REDIRECT -> Reason.REDIRECT;
      case RESPONSE_TOO_LARGE -> Reason.RESPONSE_TOO_LARGE;
      case TIMEOUT -> failure.whileConnecting() ? Reason.CONNECT_TIMEOUT : Reason.READ_TIMEOUT;
      case TLS, CONNECT, PORT -> Reason.CONNECTION_FAILED;
    };
  }

  /**
   * {@code Retry-After} em segundos ou em data HTTP, contada a partir do relógio da aplicação e
   * limitada ao teto. Valor inválido, vencido ou zero não vira espera.
   */
  @Nullable Duration retryAfter(@Nullable String value) {
    if (value == null || value.isBlank()) {
      return null;
    }
    String text = value.strip();
    Duration wait;
    if (text.matches("[0-9]{1,10}")) {
      wait = Duration.ofSeconds(Long.parseLong(text));
    } else {
      try {
        Instant at = ZonedDateTime.parse(text, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
        wait = Duration.between(clock.instant(), at);
      } catch (DateTimeParseException e) {
        return null;
      }
    }
    if (wait.isNegative() || wait.isZero()) {
      return null;
    }
    return wait.compareTo(maxRetryAfter) > 0 ? maxRetryAfter : wait;
  }

  @Override
  public void close() {
    http.close();
  }
}
