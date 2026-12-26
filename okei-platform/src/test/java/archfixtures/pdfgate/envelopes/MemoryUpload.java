package archfixtures.pdfgate.envelopes;

import io.github.okeimind.shared.pdf.gate.PdfIntake;

/** Isca: o PDF de terceiro inteiro na memória, fora dos dois usos permitidos. */
public class MemoryUpload {
  PdfIntake intake() {
    return PdfIntake.inMemory(1);
  }
}
