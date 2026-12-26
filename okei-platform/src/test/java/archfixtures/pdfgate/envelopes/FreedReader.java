package archfixtures.pdfgate.envelopes;

import io.github.okeimind.shared.pdf.BoundedPdf;
import io.github.okeimind.shared.pdf.gate.CheckedPdf;

/** Isca: usa o conteúdo antigo de um objeto que o arquivo liberou. */
public class FreedReader {
  int document(CheckedPdf pdf) {
    return pdf.freedObjects().size();
  }

  int revision(BoundedPdf revision) {
    return revision.freedObjects().size();
  }
}
