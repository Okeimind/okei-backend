package archfixtures.pdfgate.validator;

import io.github.okeimind.shared.pdf.gate.CheckedPdf;
import io.github.okeimind.shared.pdf.gate.PdfCeilings;
import io.github.okeimind.shared.pdf.gate.PdfIntake;
import io.github.okeimind.shared.pdf.gate.PdfUse;
import java.io.IOException;

/** Isca: o envio público aberto sem a conferência de entrada. */
public class PublicReopen {
  void open(PdfUse use, PdfIntake intake, String sha256, PdfCeilings ceilings) throws IOException {
    try (CheckedPdf pdf = use.reopen(intake, sha256, ceilings)) {
      pdf.pages();
    }
  }
}
