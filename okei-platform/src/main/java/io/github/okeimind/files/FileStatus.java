package io.github.okeimind.files;

import com.fasterxml.jackson.annotation.JsonValue;

/**
 * Estado do arquivo enviado. O valor é o mesmo na coluna {@code status} de {@code file} e na API,
 * sem mapeamento entre os dois.
 */
public enum FileStatus {
  /** Criado, aguardando o envio do conteúdo. */
  AWAITING_UPLOAD("awaiting_upload"),
  /** Conteúdo validado. */
  VALID("valid"),
  /** Conteúdo recusado na validação. */
  REJECTED("rejected");

  private final String value;

  FileStatus(String value) {
    this.value = value;
  }

  /** Valor gravado no banco e serializado em JSON. */
  @JsonValue
  public String value() {
    return value;
  }

  /** Converte o valor do banco ou da API. */
  public static FileStatus fromValue(String value) {
    for (FileStatus status : values()) {
      if (status.value.equals(value)) {
        return status;
      }
    }
    throw new IllegalArgumentException("Unknown file status");
  }
}
