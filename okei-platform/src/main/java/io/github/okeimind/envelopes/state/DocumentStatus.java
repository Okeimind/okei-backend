package io.github.okeimind.envelopes.state;

import com.fasterxml.jackson.annotation.JsonValue;

/**
 * Estado do documento. O valor é o mesmo na coluna {@code status} de {@code document} e na API, sem
 * mapeamento entre os dois.
 */
public enum DocumentStatus {
  /** Aguardando a conclusão do envelope. */
  PENDING("pending"),
  /** Em selagem. */
  SEALING("sealing"),
  /** Documento final selado e guardado. */
  COMPLETED("completed"),
  /** O envelope terminou sem conclusão e o documento não terá versão final. */
  NO_FINAL("no_final");

  private final String value;

  DocumentStatus(String value) {
    this.value = value;
  }

  /** Valor gravado no banco e serializado em JSON. */
  @JsonValue
  public String value() {
    return value;
  }

  /** Converte o valor do banco ou da API. */
  public static DocumentStatus fromValue(String value) {
    for (DocumentStatus status : values()) {
      if (status.value.equals(value)) {
        return status;
      }
    }
    throw new IllegalArgumentException("Unknown document status");
  }
}
