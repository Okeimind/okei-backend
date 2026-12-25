package io.github.okeimind.shared.pdf.gate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import io.github.okeimind.ops.CapturedLogs;
import io.github.okeimind.shared.TestEnvironments;
import io.github.okeimind.shared.pdf.HostilePdfs;
import java.util.UUID;
import org.apache.commons.logging.LogFactory;
import org.apache.pdfbox.Loader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.context.annotation.Configuration;

/**
 * Com a configuração de log da aplicação, o que o PDFBox diz do arquivo não sai em linha alguma.
 */
@SpringBootTest(
    classes = PdfLibraryLogTest.OnlyTheLogConfiguration.class,
    webEnvironment = WebEnvironment.NONE,
    properties = TestEnvironments.OUTSIDE_LOCAL_MODE)
class PdfLibraryLogTest {

  @Configuration
  static class OnlyTheLogConfiguration {}

  private static final String LIBRARY = "org.apache.pdfbox";

  @Test
  void noPieceOfTheFileReachesTheLog() {
    String piece = "piece-" + UUID.randomUUID();
    Logger library = (Logger) LoggerFactory.getLogger(LIBRARY);
    Level configured = library.getLevel();

    assertThat(logOfOpening(piece)).doesNotContain(piece, LIBRARY);
    library.setLevel(Level.WARN);
    try {
      assertThat(logOfOpening(piece)).as("the file makes the library write").contains(piece);
    } finally {
      library.setLevel(configured);
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"org.apache.pdfbox.cos.COSDocument", "org.apache.fontbox.ttf.TTFParser"})
  void theLoggersOfTheLibraryAreOff(String logger) {
    assertThat(LogFactory.getLog(logger).isFatalEnabled()).isFalse();
  }

  /** O modo tolerante cita no aviso a linha da tabela que não entendeu. */
  private static String logOfOpening(String piece) {
    HostilePdfs.Writer pdf = new HostilePdfs.Writer().body();
    int start = pdf.size();
    pdf.raw("xref\n" + piece + " 5\ntrailer\n<</Size 5/Root 1 0 R>>\n");
    pdf.raw("startxref\n" + start + "\n%%EOF\n");
    try (CapturedLogs captured = CapturedLogs.start()) {
      catchThrowable(() -> Loader.loadPDF(pdf.bytes()).close());
      return String.join("", captured.lines());
    }
  }
}
