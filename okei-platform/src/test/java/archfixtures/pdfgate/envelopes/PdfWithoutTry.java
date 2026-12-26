package archfixtures.pdfgate.envelopes;

import io.github.okeimind.shared.pdf.gate.PdfCeilings;
import io.github.okeimind.shared.pdf.gate.PdfGate;
import io.github.okeimind.shared.pdf.gate.PdfIntake;
import io.github.okeimind.shared.pdf.gate.PdfUse;
import java.io.IOException;

/** Isca: o uso fecha, e o documento dele não. */
public class PdfWithoutTry {
  int pages(PdfGate gate, PdfIntake intake, PdfCeilings ceilings) throws IOException {
    try (PdfUse use = gate.enter()) {
      return use.admit(intake, ceilings).pages().size();
    }
  }
}
