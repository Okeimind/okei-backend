package archfixtures.pdfgate.validator;

import io.github.okeimind.shared.pdf.gate.CheckedPdf;
import io.github.okeimind.shared.pdf.gate.PdfCeilings;
import io.github.okeimind.shared.pdf.gate.PdfGate;
import io.github.okeimind.shared.pdf.gate.PdfIntake;
import io.github.okeimind.shared.pdf.gate.PdfUse;
import java.io.IOException;

/** Cumpre as regras: o envio público chega na memória e passa pela conferência de entrada. */
public class PublicUpload {
  int pages(PdfGate gate, PdfCeilings ceilings) throws IOException {
    try (PdfUse use = gate.enter();
        CheckedPdf pdf = use.admit(PdfIntake.inMemory(1), ceilings)) {
      return pdf.pages().size();
    }
  }
}
