package io.github.okeimind.shared.pdf;

/**
 * O PDF não foi aberto porque os documentos em curso ocupam o que o processo reserva para eles. Não
 * diz nada sobre o arquivo, que nem foi lido: o chamador pede para tentar de novo.
 */
public final class PdfBusyException extends RuntimeException {

  private static final long serialVersionUID = 1L;

  /** O que faltou. */
  public enum Reason {
    /** Todas as aberturas simultâneas do processo estão em uso. */
    PERMITS,
    /** A limpeza da memória dos nomes esperou os documentos abertos até o fim do prazo. */
    CLEANUP
  }

  private final Reason reason;

  public PdfBusyException(Reason reason) {
    super("PDF not opened: " + reason);
    this.reason = reason;
  }

  public Reason reason() {
    return reason;
  }
}
