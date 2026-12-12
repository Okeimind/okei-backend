package io.github.okeimind.shared;

import java.util.Objects;

/**
 * O pedido foi recusado: pela TSA (estado {@code rejection}, ou HTTP 4xx fora do 429) ou pela
 * própria porta, antes de abrir conexão, por algoritmo ou resumo inválido. Repetir o mesmo pedido
 * não adianta.
 */
public final class TimestampRejectedException extends TimestampException {

  private static final long serialVersionUID = 1L;

  /** Motivos de recusa. */
  public enum Reason {
    REJECTED_BY_TSA("rejected_by_tsa"),
    HTTP_STATUS("http_status"),
    UNSUPPORTED_DIGEST_ALGORITHM("unsupported_digest_algorithm"),
    INVALID_DIGEST("invalid_digest");

    private final String value;

    Reason(String value) {
      this.value = value;
    }

    public String value() {
      return value;
    }
  }

  private final Reason kind;

  public TimestampRejectedException(TimestampEnvironment environment, Reason reason) {
    super(environment, Objects.requireNonNull(reason, "reason").value(), "Time-stamp rejected");
    this.kind = reason;
  }

  public Reason kind() {
    return kind;
  }

  @Override
  public boolean retryable() {
    return false;
  }
}
