package io.github.okeimind.shared.pdf;

/** Motivo da recusa de um PDF, sem dado do arquivo. */
public enum PdfRefusal {
  /** O arquivo não começa por {@code %PDF-}. */
  NOT_PDF,
  /** A estrutura não segue o formato. */
  MALFORMED,
  /** O arquivo é cifrado, com ou sem senha de abertura. */
  ENCRYPTED,
  /** A leitura passou de um dos {@link PdfLimits}. */
  LIMIT_EXCEEDED,
  /** Uma referência aponta para objeto que está no corpo do arquivo e falta na tabela. */
  HIDDEN_OBJECT,
  /** A thread que lê foi interrompida. */
  INTERRUPTED
}
