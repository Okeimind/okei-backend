package archfixtures.pdfgate.envelopes;

import io.github.okeimind.shared.pdf.gate.PdfGate;
import io.github.okeimind.shared.pdf.gate.PdfUse;
import java.util.function.Supplier;

/** Isca: a referência de método entrega o uso a quem ninguém confere. */
public class UseReference {
  Supplier<PdfUse> uses(PdfGate gate) {
    return gate::enter;
  }
}
