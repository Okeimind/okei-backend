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

  static final ParsedNames SHARED =
      new ParsedNames(64L << 20, Duration.ofSeconds(5), ParsedNames::clearPdfBoxNames);

  private final long pendingAbove;
  private final Duration longestWait;
  private final Runnable clear;

  private int open;
  private long retained;

  ParsedNames(long pendingAbove, Duration longestWait, Runnable clear) {
    this.pendingAbove = pendingAbove;
    this.longestWait = longestWait;
    this.clear = clear;
  }

  /**
   * Registra um documento aberto, à espera da limpeza se ela estiver pendente.
   *
   * @throws PdfBusyException se os documentos abertos não fecharem dentro do prazo
   */
  synchronized void open() {
    long deadline = System.nanoTime() + longestWait.toNanos();
    while (open > 0 && retained > pendingAbove) {
      long left = deadline - System.nanoTime();
      if (left <= 0) {
        throw new PdfBusyException();
      }
      try {
        wait(Math.max(1, left / 1_000_000));
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new PdfRefusedException(PdfRefusal.INTERRUPTED);
      }
    }
    open++;
  }

  /** Soma o que os nomes lidos ocupam no mapa. Nome repetido conta de novo: o valor é um teto. */
  synchronized void read(long names, long bytes) {
    retained += names * NAME_OVERHEAD + bytes;
  }

  /** Registra o fechamento, e limpa se era o último documento aberto. */
  synchronized void close() {
    open--;
    if (open == 0) {
      clear.run();
      retained = 0;
      notifyAll();
    }
  }

  synchronized long retainedBytes() {
    return retained;
  }

  /** O método do PDFBox está marcado para sair na versão 4. */
  @SuppressWarnings("deprecation")
  private static void clearPdfBoxNames() {
    COSName.clearResources();
  }
}
