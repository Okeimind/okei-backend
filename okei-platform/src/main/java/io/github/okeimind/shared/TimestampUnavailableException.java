package io.github.okeimind.shared;

import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * A TSA não respondeu, respondeu fora do prazo, com erro de servidor ou com uma resposta ilegível.
 * Vale pedir de novo mais tarde; a porta não repete o pedido por conta própria.
 */
public final class TimestampUnavailableException extends TimestampException {

  private static final long serialVersionUID = 1L;

  /** Motivos de indisponibilidade. */
  public enum Reason {
    CONNECTION_FAILED("connection_failed"),
    /** O nome da TSA resolveu, na hora da conexão, só para endereços que a guarda recusa. */
    BLOCKED_ADDRESS("blocked_address"),
    CONNECT_TIMEOUT("connect_timeout"),
    READ_TIMEOUT("read_timeout"),
    HTTP_STATUS("http_status"),
    REDIRECT("redirect"),
    RESPONSE_TOO_LARGE("response_too_large"),
    MALFORMED_RESPONSE("malformed_response"),
    TSA_UNAVAILABLE("tsa_unavailable");

    private final String value;

    Reason(String value) {
      this.value = value;
    }

    public String value() {
      return value;
    }
  }

  private final Reason kind;
  private final @Nullable Duration retryAfter;

  public TimestampUnavailableException(
      TimestampEnvironment environment, Reason reason, @Nullable Duration retryAfter) {
    super(environment, Objects.requireNonNull(reason, "reason").value(), "TSA unavailable");
    if (retryAfter != null && (retryAfter.isNegative() || retryAfter.isZero())) {
      throw new IllegalArgumentException("retryAfter must be positive");
    }
    this.kind = reason;
    this.retryAfter = retryAfter;
  }

  public TimestampUnavailableException(TimestampEnvironment environment, Reason reason) {
    this(environment, reason, null);
  }

  public Reason kind() {
    return kind;
  }

  /** Espera pedida pela TSA no {@code Retry-After}, já limitada ao teto da configuração. */
  public Optional<Duration> retryAfter() {
    return Optional.ofNullable(retryAfter);
  }

  @Override
  public boolean retryable() {
    return true;
  }
}
