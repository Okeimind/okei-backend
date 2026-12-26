package io.github.okeimind.shared.pdf.gate;

/** O conteúdo não tem o SHA-256 do arquivo que foi conferido na entrada. O PDF não foi aberto. */
public final class PdfDigestMismatchException extends RuntimeException {

  private static final long serialVersionUID = 1L;

  public PdfDigestMismatchException() {
    super("PDF content does not match the recorded digest");
  }
}
