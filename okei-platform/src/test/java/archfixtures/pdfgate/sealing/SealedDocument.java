package archfixtures.pdfgate.sealing;

import io.github.okeimind.shared.pdf.gate.CheckedPdf;
import io.github.okeimind.shared.pdf.gate.PdfCeilings;
import io.github.okeimind.shared.pdf.gate.PdfIntake;
import io.github.okeimind.shared.pdf.gate.PdfUse;
import java.io.IOException;

/** Cumpre as regras: o selo abre o que ele mesmo produziu. */
public class SealedDocument {
  void open(PdfUse use, PdfCeilings ceilings) throws IOException {
    try (CheckedPdf pdf = use.openProduced(PdfIntake.inMemory(1), ceilings)) {
      pdf.pages();
    }
  }
}
