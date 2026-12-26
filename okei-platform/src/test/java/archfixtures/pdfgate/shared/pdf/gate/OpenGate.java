package archfixtures.pdfgate.shared.pdf.gate;

import eu.europa.esig.dss.model.DSSDocument;
import java.io.File;
import java.io.InputStream;
import java.nio.file.Path;
import org.apache.pdfbox.pdmodel.PDDocument;

/** Isca: cada método público recebe ou devolve o PDF fora do tipo conferido. */
public class OpenGate {
  public OpenGate(byte[] content) {}

  public void array(byte[] content) {}

  public void stream(InputStream content) {}

  public void file(File content) {}

  public void path(Path content) {}

  public void document(PDDocument content) {}

  public void library(DSSDocument content) {}

  public byte[] bytes() {
    return new byte[0];
  }

  void internal(byte[] content) {}
}
