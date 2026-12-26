package archfixtures.pdfgate.envelopes;

import io.github.okeimind.shared.pdf.BoundedPdf;
import io.github.okeimind.shared.pdf.gate.CheckedPdf;
import io.github.okeimind.shared.pdf.gate.PdfCeilings;
import io.github.okeimind.shared.pdf.gate.PdfGate;
import io.github.okeimind.shared.pdf.gate.PdfIntake;
import io.github.okeimind.shared.pdf.gate.PdfUse;
import java.io.IOException;

/** Cumpre as regras: entra pela porta e fecha com {@code try}. */
public class GateUser {
  int pages(PdfGate gate, PdfIntake intake, String sha256, PdfCeilings ceilings)
      throws IOException {
    try (PdfUse use = gate.enter();
        CheckedPdf pdf = use.reopen(intake, sha256, ceilings);
        BoundedPdf revision = pdf.openRevision(pdf.source().size())) {
      return pdf.pages().size() + revision.pages().size();
    }
  }
}
