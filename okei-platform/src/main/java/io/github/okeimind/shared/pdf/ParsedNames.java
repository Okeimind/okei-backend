package io.github.okeimind.shared.pdf;

import java.time.Duration;
import org.apache.pdfbox.cos.COSName;

/**
 * Memória dos nomes lidos. O PDFBox guarda num mapa estático, até o fim do processo, cada nome que
 * lê, e um arquivo com muitos nomes próprios deixa memória presa depois de fechado, aceito ou
 * recusado. Esta classe conta os documentos abertos e limpa o mapa só quando não há nenhum.
 *
 * <p>Com carga contínua, sempre há um documento aberto. Quando o volume lido passa do teto, a
 * limpeza fica pendente e as aberturas novas esperam os documentos em curso fecharem. A espera tem
 * prazo: vencido ele, a abertura é recusada com {@link PdfBusyException}. Seguir sem limpar
 * deixaria a memória crescer justamente sob uma sequência de documentos lentos.
 */
final class ParsedNames {

  /** Custo de um nome no mapa além dos bytes dele, medido em cerca de 150 bytes. */
  private static final int NAME_OVERHEAD = 150;

  static final ParsedNames SHARED = new ParsedNames(ParsedNames::clearPdfBoxNames);

  private final Runnable clear;

  private int open;
  private long retained;
  private long cleanups;
  private long waits;
  private long waitedNanos;

  ParsedNames(Runnable clear) {
    this.clear = clear;
  }

  /**
   * Registra um documento aberto, à espera da limpeza se ela estiver pendente.
   *
   * @throws PdfBusyException se os documentos abertos não fecharem dentro do prazo
   */
  synchronized void open(NameCleanup cleanup) {
    if (isPending(cleanup)) {
      long start = System.nanoTime();
      waits++;
      try {
        waitForCleanup(cleanup, start + cleanup.longestWait().toNanos());
      } finally {
        waitedNanos += System.nanoTime() - start;
      }
    }
    open++;
  }

  private boolean isPending(NameCleanup cleanup) {
    return open > 0 && retained > cleanup.pendingAbove();
  }

  private void waitForCleanup(NameCleanup cleanup, long deadline) {
    while (isPending(cleanup)) {
      long left = deadline - System.nanoTime();
      if (left <= 0) {
        throw new PdfBusyException(PdfBusyException.Reason.CLEANUP);
      }
      try {
        wait(Math.max(1, left / 1_000_000));
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new PdfRefusedException(PdfRefusal.INTERRUPTED);
      }
    }
  }

  /**
   * Registra um documento aberto enquanto outro do mesmo uso segue aberto. Não espera: a limpeza
   * pendente depende do fechamento do primeiro, e os dois ficariam parados até o prazo.
   */
  synchronized void openInside() {
    if (open == 0) {
      throw new IllegalStateException("No PDF is open");
    }
    open++;
  }

  /**
   * Soma o que os nomes lidos ocupam no mapa. O nome que está em dois documentos conta duas vezes:
   * o valor é um teto.
   */
  synchronized void read(long names, long bytes) {
    retained += names * NAME_OVERHEAD + bytes;
  }

  /** Registra o fechamento, e limpa se era o último documento aberto. */
  synchronized void close() {
    open--;
    if (open == 0) {
      clear.run();
      retained = 0;
      cleanups++;
      notifyAll();
    }
  }

  synchronized NameMemory memory() {
    return new NameMemory(open, retained, cleanups, waits, Duration.ofNanos(waitedNanos));
  }

  /** O método do PDFBox está marcado para sair na versão 4. */
  @SuppressWarnings("deprecation")
  private static void clearPdfBoxNames() {
    COSName.clearResources();
  }
}
