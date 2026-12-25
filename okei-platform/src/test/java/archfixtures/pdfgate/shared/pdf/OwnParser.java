package archfixtures.pdfgate.shared.pdf;

import java.io.IOException;
import org.apache.pdfbox.io.RandomAccessRead;
import org.apache.pdfbox.pdfparser.PDFParser;

/** Cumpre as regras: o parser limitado é deste pacote. */
public class OwnParser extends PDFParser {
  OwnParser(RandomAccessRead content) throws IOException {
    super(content);
  }
}
