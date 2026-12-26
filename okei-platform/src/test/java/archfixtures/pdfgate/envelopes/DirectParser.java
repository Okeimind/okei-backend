package archfixtures.pdfgate.envelopes;

import java.io.IOException;
import org.apache.pdfbox.io.RandomAccessRead;
import org.apache.pdfbox.pdfparser.PDFParser;
import org.apache.pdfbox.pdmodel.PDDocument;

/** Isca: usa o parser da biblioteca. */
public class DirectParser {
  PDDocument open(RandomAccessRead content) throws IOException {
    return new PDFParser(content).parse();
  }
}
