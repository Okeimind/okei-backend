package archfixtures.pdfgate.envelopes;

import io.github.okeimind.shared.pdf.gate.PdfGate;
import io.github.okeimind.shared.pdf.gate.PdfUse;
import java.io.IOException;

/** Isca: o uso só fecha quando nada falha. */
public class UseWithoutTry {
  void enter(PdfGate gate) throws IOException {
    PdfUse use = gate.enter();
    use.close();
  }
}
