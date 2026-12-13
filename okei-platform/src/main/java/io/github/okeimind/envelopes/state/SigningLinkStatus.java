package io.github.okeimind.envelopes.state;

import com.fasterxml.jackson.annotation.JsonValue;

/**
 * Estado do link de assinatura. O valor é o mesmo na coluna {@code status} de {@code signing_link}
 * e na API, sem mapeamento entre os dois.
 */
public enum SigningLinkStatus {
  /** Aceita o fluxo de assinatura. */
  ACTIVE("active"),
  /** Bloqueado por um prazo, depois de errar o código de uso único. */
  BLOCKED("blocked"),
  /** Substituído por um link novo do mesmo signatário. */
  REPLACED("replaced"),
  /** Depois da conclusão, dá acesso só ao documento final, por um prazo. */
  READ_ONLY("read_only"),
  /** Sem acesso. */
  INACTIVE("inactive");

  private final String value;

  SigningLinkStatus(String value) {
    this.value = value;
  }

  /** Valor gravado no banco e serializado em JSON. */
  @JsonValue
  public String value() {
    return value;
  }

  /** Converte o valor do banco ou da API. */
  public static SigningLinkStatus fromValue(String value) {
    for (SigningLinkStatus status : values()) {
      if (status.value.equals(value)) {
        return status;
      }
    }
    throw new IllegalArgumentException("Unknown signing_link status");
  }
}
