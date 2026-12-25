package io.github.okeimind.shared.pdf;

/**
 * O PDF não foi aberto porque a limpeza da memória dos nomes esperou demais pelos documentos
 * abertos. Não diz nada sobre o arquivo: o chamador pede para tentar de novo.
 */
public final class PdfBusyException extends RuntimeException {

  private static final long serialVersionUID = 1L;

  public PdfBusyException() {
    super("PDF name cleanup is waiting for open documents");
  }
}
