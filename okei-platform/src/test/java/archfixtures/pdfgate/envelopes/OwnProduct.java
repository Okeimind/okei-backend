package archfixtures.pdfgate.envelopes;

import io.github.okeimind.shared.pdf.gate.CheckedPdf;
import io.github.okeimind.shared.pdf.gate.PdfCeilings;
import io.github.okeimind.shared.pdf.gate.PdfIntake;
import io.github.okeimind.shared.pdf.gate.PdfUse;
import java.io.IOException;

/** Isca: declara como da plataforma um PDF que não é. */
public class OwnProduct {
  void open(PdfUse use, PdfIntake intake, PdfCeilings ceilings) throws IOException {
    try (CheckedPdf pdf = use.openProduced(intake, ceilings)) {
      pdf.pages();
    }
  }
}
