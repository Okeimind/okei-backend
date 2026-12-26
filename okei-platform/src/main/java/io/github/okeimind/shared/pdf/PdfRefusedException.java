package io.github.okeimind.shared.pdf;

/**
 * PDF recusado. Leva só o motivo: a exceção do PDFBox cita trechos do arquivo e nunca vai junto,
 * nem como causa. Não é {@link java.io.IOException} porque o PDFBox engole essa exceção quando lê
 * um objeto sob demanda e devolve nulo no lugar dele.
 */
public final class PdfRefusedException extends RuntimeException {

  private static final long serialVersionUID = 1L;

  private final PdfRefusal refusal;

  public PdfRefusedException(PdfRefusal refusal) {
    super("PDF refused: " + refusal);
    this.refusal = refusal;
  }

  public PdfRefusal refusal() {
    return refusal;
  }
}
