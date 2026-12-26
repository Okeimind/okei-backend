package archfixtures.pdfgate.envelopes;

import java.io.IOException;
import org.apache.pdfbox.io.RandomAccessRead;
import org.apache.pdfbox.pdfparser.PDFParser;

/** Isca: estende o parser da biblioteca. */
public class ExtendedParser extends PDFParser {
  ExtendedParser(RandomAccessRead content) throws IOException {
    super(content);
  }
}
