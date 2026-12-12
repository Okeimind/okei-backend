package io.github.okeimind.envelopes.state;

import com.fasterxml.jackson.annotation.JsonValue;

/**
 * Estado do signatário. O valor é o mesmo na coluna {@code status} de {@code signer} e na API, sem
 * mapeamento entre os dois.
 */
public enum SignerStatus {
  /** Ainda não abriu o documento. */
  PENDING("pending"),
  /** Abriu o documento. */
  VIEWED("viewed"),
  /** Assinou. */
  SIGNED("signed"),
  /** Recusou. */
  REFUSED("refused"),
  /** Não assinou e o envelope terminou sem conclusão. */
  CANCELED("canceled");

  private final String value;

  SignerStatus(String value) {
    this.value = value;
  }

  /** Valor gravado no banco e serializado em JSON. */
  @JsonValue
  public String value() {
    return value;
  }

  /** Converte o valor do banco ou da API. */
  public static SignerStatus fromValue(String value) {
    for (SignerStatus status : values()) {
      if (status.value.equals(value)) {
        return status;
      }
    }
    throw new IllegalArgumentException("Unknown signer status");
  }
}
