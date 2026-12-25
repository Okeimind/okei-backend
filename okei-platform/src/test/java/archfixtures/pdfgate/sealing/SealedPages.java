package archfixtures.pdfgate.sealing;

import org.apache.pdfbox.pdmodel.PDDocument;

/** Usa o PDFBox no caminho do selo. */
public class SealedPages {
  void run() {
    new PDDocument().getNumberOfPages();
  }
}
