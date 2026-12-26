package archfixtures.pdfgate.envelopes;

import java.io.IOException;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;

/** Isca: abre o PDF pela biblioteca. */
public class DirectLoader {
  int pages(byte[] content) throws IOException {
    try (PDDocument document = Loader.loadPDF(content)) {
      return document.getNumberOfPages();
    }
  }
}
