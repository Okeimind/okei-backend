package io.github.okeimind.envelopes.state;

import com.fasterxml.jackson.annotation.JsonValue;

/**
 * Estado do envelope. O valor é o mesmo na coluna {@code status} de {@code envelope} e na API, sem
 * mapeamento entre os dois.
 */
public enum EnvelopeStatus {
  /** Criado, coletando assinaturas. */
  IN_PROGRESS("in_progress"),
  /** Todas as assinaturas coletadas; os documentos finais estão sendo selados. */
  CONCLUDING("concluding"),
  /** Documentos finais selados e guardados. */
  COMPLETED("completed"),
  /** Um signatário recusou. */
  REFUSED("refused"),
  /** O prazo venceu antes da conclusão. */
  EXPIRED("expired"),
  /** O integrador cancelou. */
  CANCELED("canceled");

  private final String value;

  EnvelopeStatus(String value) {
    this.value = value;
  }

  /** Valor gravado no banco e serializado em JSON. */
  @JsonValue
  public String value() {
    return value;
  }

  /** Converte o valor do banco ou da API. */
  public static EnvelopeStatus fromValue(String value) {
    for (EnvelopeStatus status : values()) {
      if (status.value.equals(value)) {
        return status;
      }
    }
    throw new IllegalArgumentException("Unknown envelope status");
  }
}
