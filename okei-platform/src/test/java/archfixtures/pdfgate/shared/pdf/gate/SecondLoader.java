package archfixtures.pdfgate.shared.pdf.gate;

import java.io.IOException;
import org.apache.pdfbox.Loader;

/** Isca: a própria porta não usa o modo tolerante da biblioteca. */
class SecondLoader {
  void open(byte[] content) throws IOException {
    Loader.loadPDF(content).close();
  }
}
