package archfixtures.pdfgate.webhooks;

import org.apache.pdfbox.pdmodel.PDDocument;

/** Usa o PDFBox no caminho de um tratador. */
public class PageCounter {
  void run() {
    new PDDocument().getNumberOfPages();
  }
}
