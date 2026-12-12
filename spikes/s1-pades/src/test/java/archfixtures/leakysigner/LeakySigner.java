package archfixtures.leakysigner;

import org.apache.pdfbox.pdmodel.PDDocument;

/** Isca: assinante que abre PDF. A regra de isolamento do assinante precisa recusar esta classe. */
public final class LeakySigner {

  private LeakySigner() {}

  public static int pages(PDDocument document) {
    return document.getNumberOfPages();
  }
}
