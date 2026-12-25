package archfixtures.pdfgate.envelopes;

import io.github.okeimind.shared.pdf.BoundedPdf;
import io.github.okeimind.shared.pdf.NameCleanup;
import io.github.okeimind.shared.pdf.PdfLimits;
import java.io.IOException;
import org.apache.pdfbox.io.IOUtils;
import org.apache.pdfbox.io.RandomAccessRead;

/** Isca: abre com limites, mas sem ocupar a vaga nem conferir. */
public class GateBypass {
  void open(RandomAccessRead content, PdfLimits limits, NameCleanup cleanup) throws IOException {
    BoundedPdf.open(content, limits, IOUtils.createMemoryOnlyStreamCache(), cleanup).close();
  }
}
