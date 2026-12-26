package archfixtures.pdfgate.envelopes;

import java.io.File;
import java.io.IOException;
import org.apache.pdfbox.multipdf.PDFMergerUtility;

/** Isca: a junção de PDFs abre cada um pela biblioteca. */
public class HiddenLoader {
  void merge(File content) throws IOException {
    new PDFMergerUtility().addSource(content);
  }
}
