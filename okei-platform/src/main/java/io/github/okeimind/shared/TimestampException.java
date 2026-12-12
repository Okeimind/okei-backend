package io.github.okeimind.shared;

import java.util.Objects;

/**
 * Falha da {@link TimestampPort}. Toda falha da porta é uma subclasse desta; nenhuma outra exceção
 * sai da porta.
 *
 * <p>A mensagem é fixa: leva o ambiente e o {@link #reason()}, nunca o resumo, o token, a URL, as
 * credenciais nem o texto que a TSA devolveu. Pelo mesmo motivo a exceção não carrega causa.
 */
public abstract sealed class TimestampException extends RuntimeException
    permits TimestampUnavailableException,
        TimestampRejectedException,
        InvalidTimestampException,
        TimestampNotConfiguredException,
        TimestampCalledInTransactionException {

  private static final long serialVersionUID = 1L;

  private final TimestampEnvironment environment;
  private final String reason;

  TimestampException(TimestampEnvironment environment, String reason, String summary) {
    super(
        summary
            + " (environment "
            + Objects.requireNonNull(environment, "environment").value()
            + ", reason "
            + Objects.requireNonNull(reason, "reason")
            + ")");
    this.environment = environment;
    this.reason = reason;
  }

  public TimestampEnvironment environment() {
    return environment;
  }

  /** Motivo da falha, de um conjunto fixo por subclasse, em minúsculas com sublinhado. */
  public String reason() {
    return reason;
  }

  /** Indica se vale pedir de novo mais tarde. Só a TSA indisponível é repetível. */
  public abstract boolean retryable();
}
